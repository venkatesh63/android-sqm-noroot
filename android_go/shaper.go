package actcake

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net"
	"os"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

const (
	numFlows = 1024
	maxQueue = 2048
	quantum  = int64(1514)
	nicID    = tcpip.NICID(1)
	mtu      = 1500
)

type queuedPkt struct {
	data      []byte
	enqueueNs int64
	flowHash  uint32
}

type flowBucket struct {
	pkts         []queuedPkt
	deficit      int64
	inActive     bool
	firstAboveNs int64
	dropNextNs   int64
	dropCount    uint32
	dropping     bool
}

type cakeConfig struct {
	downBps  float64
	upBps    float64
	rttNs    int64
	targetNs int64
	overhead int
}

type dirShaper struct {
	mu          sync.Mutex
	cond        *sync.Cond
	flows       [numFlows]flowBucket
	active      []int
	totalPkts   int
	nextSendNs  int64
	bytesPassed atomic.Uint64
	drops       atomic.Uint64
	activeFlows atomic.Uint64
}

func newDirShaper() *dirShaper {
	d := &dirShaper{}
	d.cond = sync.NewCond(&d.mu)
	return d
}

func hashPacket(p []byte) uint32 {
	if len(p) < 20 {
		return 0
	}
	h := uint32(2166136261)
	mix := func(b []byte) {
		for _, v := range b {
			h ^= uint32(v)
			h *= 16777619
		}
	}
	ver := p[0] >> 4
	if ver == 4 {
		ihl := int(p[0]&0x0F) * 4
		proto := p[9]
		mix([]byte{proto})
		mix(p[12:20])
		if (proto == 6 || proto == 17) && len(p) >= ihl+4 {
			mix(p[ihl : ihl+4])
		}
	} else if ver == 6 && len(p) >= 40 {
		proto := p[6]
		mix([]byte{proto})
		mix(p[8:40])
		if (proto == 6 || proto == 17) && len(p) >= 44 {
			mix(p[40:44])
		}
	}
	return h
}

func tryMarkECN(p []byte) bool {
	if len(p) < 20 {
		return false
	}
	ver := p[0] >> 4
	if ver == 4 {
		ecn := p[1] & 0x03
		if ecn == 1 || ecn == 2 {
			oldWord := binary.BigEndian.Uint16(p[0:2])
			p[1] = (p[1] & 0xFC) | 0x03
			newWord := binary.BigEndian.Uint16(p[0:2])
			oldSum := ^binary.BigEndian.Uint16(p[10:12])
			sum := uint32(oldSum) + uint32(^oldWord) + uint32(newWord)
			for (sum >> 16) != 0 {
				sum = (sum & 0xFFFF) + (sum >> 16)
			}
			binary.BigEndian.PutUint16(p[10:12], ^uint16(sum))
			return true
		}
	} else if ver == 6 && len(p) >= 40 {
		tc := ((p[0] & 0x0F) << 4) | (p[1] >> 4)
		ecn := tc & 0x03
		if ecn == 1 || ecn == 2 {
			tc = (tc & 0xFC) | 0x03
			p[0] = (p[0] & 0xF0) | (tc >> 4)
			p[1] = (p[1] & 0x0F) | ((tc & 0x0F) << 4)
			return true
		}
	}
	return false
}

func (d *dirShaper) enqueue(raw []byte) {
	cp := make([]byte, len(raw))
	copy(cp, raw)
	pkt := queuedPkt{
		data:      cp,
		enqueueNs: time.Now().UnixNano(),
		flowHash:  hashPacket(cp),
	}

	d.mu.Lock()
	if d.totalPkts >= maxQueue {
		d.drops.Add(1)
		d.mu.Unlock()
		return
	}
	idx := int(pkt.flowHash & (numFlows - 1))
	fq := &d.flows[idx]
	fq.pkts = append(fq.pkts, pkt)
	d.totalPkts++
	if !fq.inActive {
		fq.inActive = true
		fq.deficit = quantum
		d.active = append(d.active, idx)
		d.activeFlows.Store(uint64(len(d.active)))
	}
	d.mu.Unlock()
	d.cond.Signal()
}

func (d *dirShaper) wake() {
	d.mu.Lock()
	d.cond.Broadcast()
	d.mu.Unlock()
}

func (d *dirShaper) run(ctx context.Context, cfgMu *sync.RWMutex, cfg *cakeConfig, isUpload bool, emit func([]byte)) {
	for {
		d.mu.Lock()
		for len(d.active) == 0 && ctx.Err() == nil {
			d.cond.Wait()
		}
		if ctx.Err() != nil {
			d.mu.Unlock()
			return
		}

		cfgMu.RLock()
		rateBps := cfg.downBps
		if isUpload {
			rateBps = cfg.upBps
		}
		rttNs := cfg.rttNs
		targetNs := cfg.targetNs
		overhead := cfg.overhead
		cfgMu.RUnlock()
		if rateBps < 64000 {
			rateBps = 64000
		}

		now := time.Now().UnixNano()
		var outPkt []byte
		var waitUntil int64

		for len(d.active) > 0 {
			idx := d.active[0]
			d.active = d.active[1:]
			fq := &d.flows[idx]

			for len(fq.pkts) > 0 {
				front := &fq.pkts[0]
				sojourn := now - front.enqueueNs
				okToDrop := false
				if sojourn < targetNs || d.totalPkts <= 2 {
					fq.firstAboveNs = 0
				} else if fq.firstAboveNs == 0 {
					fq.firstAboveNs = now + rttNs
				} else if now >= fq.firstAboveNs {
					okToDrop = true
				}

				if fq.dropping {
					if !okToDrop {
						fq.dropping = false
					} else if now >= fq.dropNextNs {
						fq.dropCount++
						delta := int64(float64(rttNs) / math.Sqrt(float64(fq.dropCount)))
						fq.dropNextNs = now + delta
						if !tryMarkECN(front.data) {
							fq.pkts = fq.pkts[1:]
							d.totalPkts--
							d.drops.Add(1)
							continue
						}
					}
				} else if okToDrop {
					fq.dropping = true
					fq.dropCount = 1
					fq.dropNextNs = now + rttNs
					if !tryMarkECN(front.data) {
						fq.pkts = fq.pkts[1:]
						d.totalPkts--
						d.drops.Add(1)
						continue
					}
				}
				break
			}

			if len(fq.pkts) == 0 {
				fq.inActive = false
				d.activeFlows.Store(uint64(len(d.active)))
				continue
			}

			wireBytes := int64(len(fq.pkts[0].data) + overhead)
			if wireBytes <= fq.deficit {
				fq.deficit -= wireBytes
				outPkt = fq.pkts[0].data
				fq.pkts = fq.pkts[1:]
				d.totalPkts--
				if len(fq.pkts) > 0 {
					d.active = append([]int{idx}, d.active...)
				} else {
					fq.inActive = false
				}
				d.activeFlows.Store(uint64(len(d.active)))

				txNs := int64((float64(wireBytes) * 8.0 * 1e9) / rateBps)
				floor := now - 2_000_000
				if d.nextSendNs < floor {
					d.nextSendNs = floor
				}
				waitUntil = d.nextSendNs
				d.nextSendNs += txNs
				break
			} else {
				fq.deficit += quantum
				d.active = append(d.active, idx)
			}
		}
		d.mu.Unlock()

		if outPkt == nil {
			continue
		}

		if rem := waitUntil - time.Now().UnixNano(); rem > 0 {
			timer := time.NewTimer(time.Duration(rem))
			select {
			case <-timer.C:
			case <-ctx.Done():
				timer.Stop()
				return
			}
		}
		emit(outPkt)
		d.bytesPassed.Add(uint64(len(outPkt)))
	}
}

type engine struct {
	mu      sync.Mutex
	cfgMu   sync.RWMutex
	cfg     cakeConfig
	running bool
	cancel  context.CancelFunc
	tunFile *os.File
	ipStack *stack.Stack
	linkEP  *channel.Endpoint
	up      *dirShaper
	down    *dirShaper
}

var eng = &engine{}

func setConfig(downMbps, upMbps, pct float64, rttMs, overhead int64) {
	if pct < 10 {
		pct = 10
	}
	if pct > 100 {
		pct = 100
	}
	if rttMs < 10 {
		rttMs = 10
	}
	if overhead < 0 {
		overhead = 0
	}
	rttNs := rttMs * 1_000_000
	targetNs := rttNs / 20
	if targetNs < 5_000_000 {
		targetNs = 5_000_000
	}
	eng.cfgMu.Lock()
	eng.cfg = cakeConfig{
		downBps:  downMbps * (pct / 100.0) * 1e6,
		upBps:    upMbps * (pct / 100.0) * 1e6,
		rttNs:    rttNs,
		targetNs: targetNs,
		overhead: int(overhead),
	}
	eng.cfgMu.Unlock()
}

func Update(downMbps, upMbps, pct float64, rttMs, overhead int64) {
	setConfig(downMbps, upMbps, pct, rttMs, overhead)
}

func Start(tunFd int64, downMbps, upMbps, pct float64, rttMs, overhead int64) error {
	eng.mu.Lock()
	defer eng.mu.Unlock()
	if eng.running {
		setConfig(downMbps, upMbps, pct, rttMs, overhead)
		return nil
	}
	setConfig(downMbps, upMbps, pct, rttMs, overhead)

	dupFd, err := syscall.Dup(int(tunFd))
	if err != nil {
		return fmt.Errorf("dup tun fd: %w", err)
	}
	tunFile := os.NewFile(uintptr(dupFd), "tun")

	s := stack.New(stack.Options{
		NetworkProtocols: []stack.NetworkProtocolFactory{
			ipv4.NewProtocol,
			ipv6.NewProtocol,
		},
		TransportProtocols: []stack.TransportProtocolFactory{
			tcp.NewProtocol,
			udp.NewProtocol,
			icmp.NewProtocol4,
			icmp.NewProtocol6,
		},
	})

	linkEP := channel.New(1024, mtu, "")
	if tcperr := s.CreateNIC(nicID, linkEP); tcperr != nil {
		_ = tunFile.Close()
		return errors.New(tcperr.String())
	}
	_ = s.SetPromiscuousMode(nicID, true)
	_ = s.SetSpoofing(nicID, true)
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: nicID},
		{Destination: header.IPv6EmptySubnet, NIC: nicID},
	})

	tcpFwd := tcp.NewForwarder(s, 0, 2048, func(r *tcp.ForwarderRequest) {
		id := r.ID()
		var wq waiter.Queue
		ep, tcperr := r.CreateEndpoint(&wq)
		if tcperr != nil {
			r.Complete(true)
			return
		}
		r.Complete(false)
		client := gonet.NewTCPConn(&wq, ep)
		go func() {
			defer client.Close()
			target := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
			remote, err := net.DialTimeout("tcp", target, 10*time.Second)
			if err != nil {
				return
			}
			defer remote.Close()
			var wg sync.WaitGroup
			wg.Add(2)
			go func() {
				defer wg.Done()
				_, _ = io.Copy(remote, client)
				if tc, ok := remote.(*net.TCPConn); ok {
					_ = tc.CloseWrite()
				}
			}()
			go func() {
				defer wg.Done()
				_, _ = io.Copy(client, remote)
				_ = client.CloseWrite()
			}()
			wg.Wait()
		}()
	})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

	udpFwd := udp.NewForwarder(s, func(r *udp.ForwarderRequest) {
		id := r.ID()
		var wq waiter.Queue
		ep, tcperr := r.CreateEndpoint(&wq)
		if tcperr != nil {
			return
		}
		client := gonet.NewUDPConn(&wq, ep)
		go func() {
			defer client.Close()
			target := net.JoinHostPort(id.LocalAddress.String(), strconv.Itoa(int(id.LocalPort)))
			remote, err := net.DialTimeout("udp", target, 5*time.Second)
			if err != nil {
				return
			}
			defer remote.Close()
			done := make(chan struct{})
			go func() {
				defer close(done)
				buf := make([]byte, 65535)
				for {
					_ = remote.SetReadDeadline(time.Now().Add(45 * time.Second))
					n, err := remote.Read(buf)
					if err != nil {
						return
					}
					if _, err := client.Write(buf[:n]); err != nil {
						return
					}
				}
			}()
			buf := make([]byte, 65535)
			for {
				_ = client.SetReadDeadline(time.Now().Add(45 * time.Second))
				n, err := client.Read(buf)
				if err != nil {
					break
				}
				if _, err := remote.Write(buf[:n]); err != nil {
					break
				}
			}
			_ = remote.Close()
			<-done
		}()
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)

	ctx, cancel := context.WithCancel(context.Background())
	up := newDirShaper()
	down := newDirShaper()

	eng.cancel = cancel
	eng.tunFile = tunFile
	eng.ipStack = s
	eng.linkEP = linkEP
	eng.up = up
	eng.down = down
	eng.running = true

	// Upload: TUN -> CAKE Upload Shaper -> gVisor netstack
	go up.run(ctx, &eng.cfgMu, &eng.cfg, true, func(pkt []byte) {
		if len(pkt) < 1 {
			return
		}
		var proto tcpip.NetworkProtocolNumber
		switch pkt[0] >> 4 {
		case 4:
			proto = ipv4.ProtocolNumber
		case 6:
			proto = ipv6.ProtocolNumber
		default:
			return
		}
		pkb := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(pkt),
		})
		linkEP.InjectInbound(proto, pkb)
		pkb.DecRef()
	})

	// Download: gVisor netstack -> CAKE Download Shaper -> TUN
	go down.run(ctx, &eng.cfgMu, &eng.cfg, false, func(pkt []byte) {
		_, _ = tunFile.Write(pkt)
	})

	// Read raw packets from Android TUN
	go func() {
		buf := make([]byte, 65535)
		for ctx.Err() == nil {
			n, err := tunFile.Read(buf)
			if err != nil {
				return
			}
			if n > 0 {
				up.enqueue(buf[:n])
			}
		}
	}()

	// Read raw packets generated by gVisor back toward Android apps
	go func() {
		for ctx.Err() == nil {
			pkt := linkEP.ReadContext(ctx)
			if pkt == nil {
				return
			}
			v := pkt.ToView()
			down.enqueue(v.AsSlice())
			v.Release()
			pkt.DecRef()
		}
	}()

	return nil
}

func Stop() {
	eng.mu.Lock()
	defer eng.mu.Unlock()
	if !eng.running {
		return
	}
	eng.running = false
	if eng.cancel != nil {
		eng.cancel()
	}
	if eng.up != nil {
		eng.up.wake()
	}
	if eng.down != nil {
		eng.down.wake()
	}
	if eng.tunFile != nil {
		_ = eng.tunFile.Close()
		eng.tunFile = nil
	}
	if eng.ipStack != nil {
		eng.ipStack.Close()
		eng.ipStack = nil
	}
}

func GetStatsJson() string {
	eng.mu.Lock()
	running := eng.running
	up := eng.up
	down := eng.down
	eng.mu.Unlock()

	st := map[string]any{
		"running": running,
	}
	if up != nil && down != nil {
		st["downBytes"] = down.bytesPassed.Load()
		st["upBytes"] = up.bytesPassed.Load()
		st["downDrops"] = down.drops.Load()
		st["upDrops"] = up.drops.Load()
		st["activeFlows"] = down.activeFlows.Load() + up.activeFlows.Load()
	}
	b, _ := json.Marshal(st)
	return string(b)
}
