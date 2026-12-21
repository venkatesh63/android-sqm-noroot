#define NOMINMAX
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <mmsystem.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <deque>
#include <mutex>
#include <thread>
#include <vector>
#include "windivert.h"

namespace {

using Clock = std::chrono::steady_clock;

inline int64_t now_ns() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               Clock::now().time_since_epoch())
        .count();
}

struct Packet {
    std::vector<uint8_t> data;
    WINDIVERT_ADDRESS addr;
    int64_t enqueue_ns;
    uint32_t flow_hash;
};

struct FlowQueue {
    std::deque<Packet> pkts;
    int64_t deficit = 0;
    bool in_active = false;
    int64_t first_above_ns = 0;
    int64_t drop_next_ns = 0;
    uint32_t drop_count = 0;
    bool dropping = false;
};

struct Config {
    double down_bps = 288000000.0;
    double up_bps = 288000000.0;
    int64_t rtt_ns = 100000000;
    int64_t target_ns = 5000000;
    int overhead = 18;
};

static uint32_t hash_flow(const uint8_t* p, UINT len) {
    if (len < 20) return 0;
    uint8_t ver = p[0] >> 4;
    uint32_t h = 2166136261u;
    auto mix = [&](const uint8_t* b, size_t n) {
        for (size_t i = 0; i < n; ++i) {
            h ^= b[i];
            h *= 16777619u;
        }
    };
    if (ver == 4 && len >= 20) {
        uint8_t ihl = (p[0] & 0x0F) * 4;
        uint8_t proto = p[9];
        mix(&proto, 1);
        mix(p + 12, 8);
        if ((proto == 6 || proto == 17) && len >= static_cast<UINT>(ihl + 4)) {
            mix(p + ihl, 4);
        }
    } else if (ver == 6 && len >= 40) {
        uint8_t proto = p[6];
        mix(&proto, 1);
        mix(p + 8, 32);
        if ((proto == 6 || proto == 17) && len >= 44) {
            mix(p + 40, 4);
        }
    }
    return h;
}

static bool try_mark_ecn(std::vector<uint8_t>& pkt) {
    if (pkt.size() < 20) return false;
    uint8_t ver = pkt[0] >> 4;
    if (ver == 4) {
        uint8_t ecn = pkt[1] & 0x03;
        if (ecn == 1 || ecn == 2) {
            pkt[1] = static_cast<uint8_t>((pkt[1] & 0xFC) | 0x03);
            return true;
        }
    } else if (ver == 6 && pkt.size() >= 40) {
        uint8_t tc = static_cast<uint8_t>(((pkt[0] & 0x0F) << 4) | (pkt[1] >> 4));
        uint8_t ecn = tc & 0x03;
        if (ecn == 1 || ecn == 2) {
            tc = static_cast<uint8_t>((tc & 0xFC) | 0x03);
            pkt[0] = static_cast<uint8_t>((pkt[0] & 0xF0) | (tc >> 4));
            pkt[1] = static_cast<uint8_t>((pkt[1] & 0x0F) | ((tc & 0x0F) << 4));
            return true;
        }
    }
    return false;
}

class DirectionShaper {
public:
    static constexpr size_t NUM_FLOWS = 1024;
    static constexpr size_t MAX_PACKETS = 2048;
    static constexpr int64_t QUANTUM = 1514;

    std::atomic<uint64_t> bytes_passed{0};
    std::atomic<uint64_t> drops{0};
    std::atomic<uint64_t> active_flows{0};

    DirectionShaper() : flows_(NUM_FLOWS) {}

    void reset() {
        std::lock_guard<std::mutex> lk(mu_);
        for (auto& f : flows_) f = FlowQueue{};
        active_list_.clear();
        total_pkts_ = 0;
        next_send_ns_ = 0;
        bytes_passed = 0;
        drops = 0;
        active_flows = 0;
    }

    void enqueue(Packet&& pkt) {
        {
            std::lock_guard<std::mutex> lk(mu_);
            if (total_pkts_ >= MAX_PACKETS) {
                drops.fetch_add(1, std::memory_order_relaxed);
                return;
            }
            size_t idx = pkt.flow_hash & (NUM_FLOWS - 1);
            FlowQueue& fq = flows_[idx];
            fq.pkts.push_back(std::move(pkt));
            ++total_pkts_;
            if (!fq.in_active) {
                fq.in_active = true;
                fq.deficit = QUANTUM;
                active_list_.push_back(idx);
                active_flows.store(active_list_.size(), std::memory_order_relaxed);
            }
        }
        cv_.notify_one();
    }

    void wake() { cv_.notify_all(); }

    void run(HANDLE handle,
             std::mutex& send_mu,
             std::atomic<bool>& running,
             std::mutex& cfg_mu,
             Config& cfg,
             bool is_outbound) {
        while (running.load(std::memory_order_relaxed)) {
            Packet pkt;
            bool got_pkt = false;
            int64_t wait_until_ns = 0;

            double rate_bps;
            int64_t rtt_ns;
            int64_t target_ns;
            int overhead;
            {
                std::lock_guard<std::mutex> clk(cfg_mu);
                rate_bps = is_outbound ? cfg.up_bps : cfg.down_bps;
                rtt_ns = cfg.rtt_ns;
                target_ns = cfg.target_ns;
                overhead = cfg.overhead;
            }
            if (rate_bps < 64000.0) rate_bps = 64000.0;

            {
                std::unique_lock<std::mutex> lk(mu_);
                cv_.wait(lk, [&] {
                    return !running.load(std::memory_order_relaxed) || !active_list_.empty();
                });
                if (!running.load(std::memory_order_relaxed)) break;

                int64_t now = now_ns();
                while (!active_list_.empty()) {
                    size_t idx = active_list_.front();
                    active_list_.pop_front();
                    FlowQueue& fq = flows_[idx];

                    if (fq.pkts.empty()) {
                        fq.in_active = false;
                        active_flows.store(active_list_.size(), std::memory_order_relaxed);
                        continue;
                    }

                    // CoDel AQM per flow queue
                    while (!fq.pkts.empty()) {
                        Packet& front = fq.pkts.front();
                        int64_t sojourn = now - front.enqueue_ns;
                        bool ok_to_drop = false;

                        if (sojourn < target_ns || total_pkts_ <= 2) {
                            fq.first_above_ns = 0;
                        } else {
                            if (fq.first_above_ns == 0) {
                                fq.first_above_ns = now + rtt_ns;
                            } else if (now >= fq.first_above_ns) {
                                ok_to_drop = true;
                            }
                        }

                        if (fq.dropping) {
                            if (!ok_to_drop) {
                                fq.dropping = false;
                            } else if (now >= fq.drop_next_ns) {
                                fq.drop_count++;
                                int64_t delta = static_cast<int64_t>(
                                    rtt_ns / std::sqrt(static_cast<double>(fq.drop_count)));
                                fq.drop_next_ns = now + delta;
                                if (!try_mark_ecn(front.data)) {
                                    fq.pkts.pop_front();
                                    --total_pkts_;
                                    drops.fetch_add(1, std::memory_order_relaxed);
                                    continue;
                                }
                            }
                        } else if (ok_to_drop) {
                            fq.dropping = true;
                            fq.drop_count = 1;
                            fq.drop_next_ns = now + rtt_ns;
                            if (!try_mark_ecn(front.data)) {
                                fq.pkts.pop_front();
                                --total_pkts_;
                                drops.fetch_add(1, std::memory_order_relaxed);
                                continue;
                            }
                        }
                        break;
                    }

                    if (fq.pkts.empty()) {
                        fq.in_active = false;
                        active_flows.store(active_list_.size(), std::memory_order_relaxed);
                        continue;
                    }

                    int64_t wire_bytes = static_cast<int64_t>(fq.pkts.front().data.size()) + overhead;
                    if (wire_bytes <= fq.deficit) {
                        fq.deficit -= wire_bytes;
                        pkt = std::move(fq.pkts.front());
                        fq.pkts.pop_front();
                        --total_pkts_;
                        got_pkt = true;

                        if (!fq.pkts.empty()) {
                            active_list_.push_front(idx);
                        } else {
                            fq.in_active = false;
                        }
                        active_flows.store(active_list_.size(), std::memory_order_relaxed);

                        double tx_ns = (static_cast<double>(wire_bytes) * 8.0 * 1e9) / rate_bps;
                        int64_t burst_floor = now - 2000000;
                        if (next_send_ns_ < burst_floor) next_send_ns_ = burst_floor;
                        wait_until_ns = next_send_ns_;
                        next_send_ns_ += static_cast<int64_t>(tx_ns);
                        break;
                    } else {
                        fq.deficit += QUANTUM;
                        active_list_.push_back(idx);
                    }
                }
            }

            if (!got_pkt) continue;

            while (running.load(std::memory_order_relaxed)) {
                int64_t rem = wait_until_ns - now_ns();
                if (rem <= 0) break;
                if (rem > 2000000) {
                    std::this_thread::sleep_for(std::chrono::microseconds((rem - 1000000) / 1000));
                } else {
                    std::this_thread::yield();
                }
            }

            if (!running.load(std::memory_order_relaxed)) break;

            WinDivertHelperCalcChecksums(
                pkt.data.data(), static_cast<UINT>(pkt.data.size()), &pkt.addr, 0);
            {
                std::lock_guard<std::mutex> slk(send_mu);
                if (WinDivertSend(handle,
                                  pkt.data.data(),
                                  static_cast<UINT>(pkt.data.size()),
                                  nullptr,
                                  &pkt.addr)) {
                    bytes_passed.fetch_add(pkt.data.size(), std::memory_order_relaxed);
                }
            }
        }
    }

private:
    std::mutex mu_;
    std::condition_variable cv_;
    std::vector<FlowQueue> flows_;
    std::deque<size_t> active_list_;
    size_t total_pkts_ = 0;
    int64_t next_send_ns_ = 0;
};

struct EngineState {
    HANDLE handle = INVALID_HANDLE_VALUE;
    std::atomic<bool> running{false};
    std::mutex cfg_mu;
    std::mutex send_mu;
    Config cfg;
    DirectionShaper down_shaper;
    DirectionShaper up_shaper;
    std::thread recv_thread;
    std::thread down_thread;
    std::thread up_thread;
};

static EngineState g_engine;

} // namespace

extern "C" {

struct CakeStats {
    uint64_t down_bytes;
    uint64_t up_bytes;
    uint64_t down_drops;
    uint64_t up_drops;
    uint64_t active_flows;
    int32_t running;
};

__declspec(dllexport) void cake_update(
    double down_mbps, double up_mbps, double pct, int rtt_ms, int overhead) {
    if (pct < 10.0) pct = 10.0;
    if (pct > 100.0) pct = 100.0;
    if (rtt_ms < 10) rtt_ms = 10;
    if (overhead < 0) overhead = 0;

    std::lock_guard<std::mutex> lk(g_engine.cfg_mu);
    g_engine.cfg.down_bps = down_mbps * (pct / 100.0) * 1e6;
    g_engine.cfg.up_bps = up_mbps * (pct / 100.0) * 1e6;
    g_engine.cfg.rtt_ns = static_cast<int64_t>(rtt_ms) * 1000000LL;
    g_engine.cfg.target_ns =
        std::max<int64_t>(5000000LL, g_engine.cfg.rtt_ns / 20);
    g_engine.cfg.overhead = overhead;
}

__declspec(dllexport) void cake_stop() {
    if (!g_engine.running.exchange(false)) return;
    if (g_engine.handle != INVALID_HANDLE_VALUE) {
        WinDivertShutdown(g_engine.handle, WINDIVERT_SHUTDOWN_BOTH);
    }
    g_engine.down_shaper.wake();
    g_engine.up_shaper.wake();
    if (g_engine.recv_thread.joinable()) g_engine.recv_thread.join();
    if (g_engine.down_thread.joinable()) g_engine.down_thread.join();
    if (g_engine.up_thread.joinable()) g_engine.up_thread.join();
    if (g_engine.handle != INVALID_HANDLE_VALUE) {
        WinDivertClose(g_engine.handle);
        g_engine.handle = INVALID_HANDLE_VALUE;
    }
    timeEndPeriod(1);
}

__declspec(dllexport) int cake_start(
    double down_mbps, double up_mbps, double pct, int rtt_ms, int overhead) {
    if (g_engine.running.load()) {
        cake_update(down_mbps, up_mbps, pct, rtt_ms, overhead);
        return 0;
    }

    cake_update(down_mbps, up_mbps, pct, rtt_ms, overhead);
    g_engine.down_shaper.reset();
    g_engine.up_shaper.reset();

    HANDLE h = WinDivertOpen("!loopback and (ip or ipv6)", WINDIVERT_LAYER_NETWORK, 0, 0);
    if (h == INVALID_HANDLE_VALUE) {
        return static_cast<int>(GetLastError());
    }

    WinDivertSetParam(h, WINDIVERT_PARAM_QUEUE_LENGTH, 16384);
    WinDivertSetParam(h, WINDIVERT_PARAM_QUEUE_TIME, 4000);
    WinDivertSetParam(h, WINDIVERT_PARAM_QUEUE_SIZE, 33554432);

    timeBeginPeriod(1);
    g_engine.handle = h;
    g_engine.running.store(true);

    g_engine.down_thread = std::thread([] {
        g_engine.down_shaper.run(
            g_engine.handle, g_engine.send_mu, g_engine.running,
            g_engine.cfg_mu, g_engine.cfg, false);
    });

    g_engine.up_thread = std::thread([] {
        g_engine.up_shaper.run(
            g_engine.handle, g_engine.send_mu, g_engine.running,
            g_engine.cfg_mu, g_engine.cfg, true);
    });

    g_engine.recv_thread = std::thread([] {
        std::vector<uint8_t> buf(65536);
        WINDIVERT_ADDRESS addr;
        UINT pkt_len = 0;
        while (g_engine.running.load(std::memory_order_relaxed)) {
            if (!WinDivertRecv(
                    g_engine.handle, buf.data(), static_cast<UINT>(buf.size()), &pkt_len, &addr)) {
                if (!g_engine.running.load(std::memory_order_relaxed)) break;
                continue;
            }
            Packet pkt;
            pkt.data.assign(buf.begin(), buf.begin() + pkt_len);
            pkt.addr = addr;
            pkt.enqueue_ns = now_ns();
            pkt.flow_hash = hash_flow(pkt.data.data(), pkt_len);
            if (addr.Outbound) {
                g_engine.up_shaper.enqueue(std::move(pkt));
            } else {
                g_engine.down_shaper.enqueue(std::move(pkt));
            }
        }
    });

    return 0;
}

__declspec(dllexport) void cake_get_stats(CakeStats* out) {
    if (!out) return;
    out->down_bytes = g_engine.down_shaper.bytes_passed.load(std::memory_order_relaxed);
    out->up_bytes = g_engine.up_shaper.bytes_passed.load(std::memory_order_relaxed);
    out->down_drops = g_engine.down_shaper.drops.load(std::memory_order_relaxed);
    out->up_drops = g_engine.up_shaper.drops.load(std::memory_order_relaxed);
    out->active_flows =
        g_engine.down_shaper.active_flows.load(std::memory_order_relaxed) +
        g_engine.up_shaper.active_flows.load(std::memory_order_relaxed);
    out->running = g_engine.running.load(std::memory_order_relaxed) ? 1 : 0;
}

} // extern "C"
