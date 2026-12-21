import 'dart:convert';

import 'package:dartssh2/dartssh2.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

void main() => runApp(const ActCakeApp());

class ActCakeApp extends StatelessWidget {
  const ActCakeApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'ACT CAKE Manager',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(
          seedColor: Colors.teal,
          brightness: Brightness.dark,
        ),
      ),
      home: const HomePage(),
    );
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  final _hostCtrl = TextEditingController(text: '192.168.1.1');
  final _portCtrl = TextEditingController(text: '22');
  final _userCtrl = TextEditingController(text: 'root');
  final _passCtrl = TextEditingController();
  final _ifaceCtrl = TextEditingController(text: 'wan');
  final _downMbpsCtrl = TextEditingController(text: '300');
  final _upMbpsCtrl = TextEditingController(text: '300');
  final _rttCtrl = TextEditingController(text: '100ms');
  final _overheadCtrl = TextEditingController(text: '18');

  double _shaperPct = 96;
  bool _useDualHost = false;
  bool _installPackages = true;
  bool _obscurePass = true;
  bool _busy = false;
  String _output = '';

  @override
  void dispose() {
    _hostCtrl.dispose();
    _portCtrl.dispose();
    _userCtrl.dispose();
    _passCtrl.dispose();
    _ifaceCtrl.dispose();
    _downMbpsCtrl.dispose();
    _upMbpsCtrl.dispose();
    _rttCtrl.dispose();
    _overheadCtrl.dispose();
    super.dispose();
  }

  double get _downMbps => double.tryParse(_downMbpsCtrl.text.trim()) ?? 0;
  double get _upMbps => double.tryParse(_upMbpsCtrl.text.trim()) ?? 0;
  int get _downKbps => (_downMbps * (_shaperPct / 100.0) * 1000).round();
  int get _upKbps => (_upMbps * (_shaperPct / 100.0) * 1000).round();
  String get _iface =>
      _ifaceCtrl.text.trim().isEmpty ? 'wan' : _ifaceCtrl.text.trim();
  String get _rtt =>
      _rttCtrl.text.trim().isEmpty ? '100ms' : _rttCtrl.text.trim();
  int get _overhead => int.tryParse(_overheadCtrl.text.trim()) ?? 18;

  String get _iqdiscOpts =>
      _useDualHost ? 'nat rtt $_rtt dual-dsthost ingress' : 'nat rtt $_rtt';
  String get _eqdiscOpts =>
      _useDualHost ? 'nat rtt $_rtt dual-srchost' : 'nat rtt $_rtt';

  String _sh(String s) => "'${s.replaceAll("'", "'\\''")}'";

  String _buildScript() {
    final installBlock = _installPackages
        ? r'''if [ ! -x /etc/init.d/sqm ]; then
  if command -v apk >/dev/null 2>&1; then
    apk update
    apk add ip-full iptables-nft tc-full kmod-sched-cake kmod-ifb iptables-mod-ipopt || true
    apk add sqm-scripts luci-app-sqm
  else
    opkg update
    opkg install sqm-scripts luci-app-sqm kmod-sched-cake
  fi
fi'''
        : '# Skipped automatic package installation';

    const template = r'''#!/bin/sh
set -e

__INSTALL_BLOCK__

IFACE_INPUT=__IFACE__
WAN_DEV="$(ifstatus "$IFACE_INPUT" 2>/dev/null | jsonfilter -e '@.l3_device' 2>/dev/null || true)"
[ -n "$WAN_DEV" ] || WAN_DEV="$IFACE_INPUT"
echo "Target WAN device: $WAN_DEV"

# Disable Software and Hardware flow offloading so traffic hits CAKE
uci set firewall.@defaults[0].flow_offloading='0'
uci set firewall.@defaults[0].flow_offloading_hw='0'
uci commit firewall
/etc/init.d/firewall restart

# Configure SQM with CAKE + piece_of_cake.qos
for s in $(uci show sqm 2>/dev/null | sed -n 's/^sqm\.\([^.=]*\)=queue$/\1/p'); do
  uci set "sqm.${s}.enabled=0"
done
uci -q delete sqm.act_cake || true
uci set sqm.act_cake='queue'
uci set sqm.act_cake.enabled='1'
uci set sqm.act_cake.interface="$WAN_DEV"
uci set sqm.act_cake.download=__DOWN__
uci set sqm.act_cake.upload=__UP__
uci set sqm.act_cake.qdisc='cake'
uci set sqm.act_cake.script='piece_of_cake.qos'
uci set sqm.act_cake.qdisc_advanced='1'
uci set sqm.act_cake.qdisc_really_really_advanced='1'
uci set sqm.act_cake.iqdisc_opts=__IQDISC__
uci set sqm.act_cake.eqdisc_opts=__EQDISC__
uci set sqm.act_cake.linklayer='ethernet'
uci set sqm.act_cake.overhead=__OVERHEAD__
uci set sqm.act_cake.linklayer_advanced='1'
uci set sqm.act_cake.linklayer_adaptation_mechanism='cake'
uci commit sqm
/etc/init.d/sqm enable
/etc/init.d/sqm restart

echo "=== Active CAKE qdiscs ==="
tc -s qdisc show | grep -A 8 -i cake || tc -s qdisc show
''';

    return template
        .replaceAll('__INSTALL_BLOCK__', installBlock)
        .replaceAll('__IFACE__', _sh(_iface))
        .replaceAll('__DOWN__', _sh('$_downKbps'))
        .replaceAll('__UP__', _sh('$_upKbps'))
        .replaceAll('__IQDISC__', _sh(_iqdiscOpts))
        .replaceAll('__EQDISC__', _sh(_eqdiscOpts))
        .replaceAll('__OVERHEAD__', _sh('$_overhead'));
  }

  void _resetDefaults() {
    setState(() {
      _shaperPct = 96;
      _rttCtrl.text = '100ms';
      _overheadCtrl.text = '18';
      _useDualHost = false;
      _installPackages = true;
    });
  }

  Future<void> _copyScript() async {
    await Clipboard.setData(ClipboardData(text: _buildScript()));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('OpenWrt CAKE script copied to clipboard')),
    );
  }

  Future<void> _runRemote(String command, String label) async {
    final host = _hostCtrl.text.trim();
    final port = int.tryParse(_portCtrl.text.trim()) ?? 22;
    final user = _userCtrl.text.trim();
    final pass = _passCtrl.text;

    if (host.isEmpty || user.isEmpty) {
      setState(() => _output = 'Enter a valid router host/IP and username.');
      return;
    }

    setState(() {
      _busy = true;
      _output = 'Connecting to $host:$port for "$label"...';
    });

    SSHClient? client;
    try {
      final socket = await SSHSocket.connect(host, port)
          .timeout(const Duration(seconds: 12));
      client = SSHClient(
        socket,
        username: user,
        onPasswordRequest: () => pass,
      );
      final res = await client.run(command);
      final text = utf8.decode(res, allowMalformed: true).trim();
      if (mounted) {
        setState(() {
          _output = text.isEmpty ? 'Done (no output returned).' : text;
        });
      }
    } catch (e) {
      if (mounted) {
        setState(() => _output = 'SSH Error: $e');
      }
    } finally {
      client?.close();
      if (client != null) {
        try {
          await client.done.timeout(const Duration(seconds: 3));
        } catch (_) {}
      }
      if (mounted) {
        setState(() => _busy = false);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final script = _buildScript();
    return Scaffold(
      appBar: AppBar(
        title: const Text('ACT OpenWrt + CAKE'),
        actions: [
          IconButton(
            tooltip: 'Reset ACT Defaults',
            onPressed: _resetDefaults,
            icon: const Icon(Icons.restore),
          ),
        ],
      ),
      body: Center(
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 780),
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          'OpenWrt SSH Connection',
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            Expanded(
                              flex: 3,
                              child: TextField(
                                controller: _hostCtrl,
                                decoration: const InputDecoration(
                                  labelText: 'Router IP / Host',
                                  border: OutlineInputBorder(),
                                ),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: TextField(
                                controller: _portCtrl,
                                keyboardType: TextInputType.number,
                                decoration: const InputDecoration(
                                  labelText: 'Port',
                                  border: OutlineInputBorder(),
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            Expanded(
                              child: TextField(
                                controller: _userCtrl,
                                decoration: const InputDecoration(
                                  labelText: 'Username',
                                  border: OutlineInputBorder(),
                                ),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: TextField(
                                controller: _passCtrl,
                                obscureText: _obscurePass,
                                decoration: InputDecoration(
                                  labelText: 'Password',
                                  border: const OutlineInputBorder(),
                                  suffixIcon: IconButton(
                                    icon: Icon(
                                      _obscurePass
                                          ? Icons.visibility
                                          : Icons.visibility_off,
                                    ),
                                    onPressed: () => setState(
                                      () => _obscurePass = !_obscurePass,
                                    ),
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        TextField(
                          controller: _ifaceCtrl,
                          onChanged: (_) => setState(() {}),
                          decoration: const InputDecoration(
                            labelText: 'WAN Interface (e.g. wan, pppoe-wan)',
                            border: OutlineInputBorder(),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 12),
                Card(
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          'ACT CAKE Profile (piece_of_cake.qos)',
                          style: Theme.of(context).textTheme.titleMedium,
                        ),
                        const SizedBox(height: 12),
                        Row(
                          children: [
                            Expanded(
                              child: TextField(
                                controller: _downMbpsCtrl,
                                keyboardType:
                                    const TextInputType.numberWithOptions(
                                  decimal: true,
                                ),
                                onChanged: (_) => setState(() {}),
                                decoration: InputDecoration(
                                  labelText: 'Provisioned Down (Mbps)',
                                  helperText: 'Shaped: $_downKbps kbit/s',
                                  border: const OutlineInputBorder(),
                                ),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: TextField(
                                controller: _upMbpsCtrl,
                                keyboardType:
                                    const TextInputType.numberWithOptions(
                                  decimal: true,
                                ),
                                onChanged: (_) => setState(() {}),
                                decoration: InputDecoration(
                                  labelText: 'Provisioned Up (Mbps)',
                                  helperText: 'Shaped: $_upKbps kbit/s',
                                  border: const OutlineInputBorder(),
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        Text(
                          'Shaper Limit: ${_shaperPct.round()}% (Recommended: 95%–97%)',
                        ),
                        Slider(
                          value: _shaperPct,
                          min: 85,
                          max: 99,
                          divisions: 14,
                          label: '${_shaperPct.round()}%',
                          onChanged: (v) => setState(() => _shaperPct = v),
                        ),
                        const SizedBox(height: 8),
                        Row(
                          children: [
                            Expanded(
                              child: TextField(
                                controller: _rttCtrl,
                                onChanged: (_) => setState(() {}),
                                decoration: const InputDecoration(
                                  labelText: 'RTT',
                                  border: OutlineInputBorder(),
                                ),
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              child: TextField(
                                controller: _overheadCtrl,
                                keyboardType: TextInputType.number,
                                onChanged: (_) => setState(() {}),
                                decoration: const InputDecoration(
                                  labelText: 'Overhead (bytes)',
                                  border: OutlineInputBorder(),
                                ),
                              ),
                            ),
                          ],
                        ),
                        const SizedBox(height: 8),
                        Wrap(
                          spacing: 8,
                          children: [
                            ChoiceChip(
                              label: const Text('18 (IPoE)'),
                              selected: _overhead == 18,
                              onSelected: (_) =>
                                  setState(() => _overheadCtrl.text = '18'),
                            ),
                            ChoiceChip(
                              label: const Text('26 (PPPoE)'),
                              selected: _overhead == 26,
                              onSelected: (_) =>
                                  setState(() => _overheadCtrl.text = '26'),
                            ),
                            ChoiceChip(
                              label: const Text('44 (Safe)'),
                              selected: _overhead == 44,
                              onSelected: (_) =>
                                  setState(() => _overheadCtrl.text = '44'),
                            ),
                          ],
                        ),
                        SwitchListTile(
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Add per-host fairness'),
                          subtitle: const Text(
                            'Appends dual-dsthost ingress / dual-srchost',
                          ),
                          value: _useDualHost,
                          onChanged: (v) => setState(() => _useDualHost = v),
                        ),
                        SwitchListTile(
                          contentPadding: EdgeInsets.zero,
                          title: const Text('Auto-install SQM if missing'),
                          subtitle: const Text(
                            'Supports OpenWrt 25.12+ (apk) & 24.10 (opkg)',
                          ),
                          value: _installPackages,
                          onChanged: (v) =>
                              setState(() => _installPackages = v),
                        ),
                        const Text(
                          'Flow Offloading: Both Software and Hardware flow offloading will be forced OFF (0).',
                          style: TextStyle(fontSize: 12),
                        ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    FilledButton.icon(
                      onPressed: _busy || _downKbps <= 0 || _upKbps <= 0
                          ? null
                          : () => _runRemote(script, 'Apply ACT CAKE'),
                      icon: const Icon(Icons.rocket_launch),
                      label: const Text('Apply to OpenWrt'),
                    ),
                    OutlinedButton.icon(
                      onPressed: _busy
                          ? null
                          : () => _runRemote(
                                'uci show firewall.@defaults[0] | grep flow_offloading || true; echo "---"; uci show sqm || true; echo "---"; tc -s qdisc show',
                                'Status Check',
                              ),
                      icon: const Icon(Icons.monitor_heart_outlined),
                      label: const Text('Check Status'),
                    ),
                    OutlinedButton.icon(
                      onPressed: _copyScript,
                      icon: const Icon(Icons.copy),
                      label: const Text('Copy Script'),
                    ),
                  ],
                ),
                if (_busy) ...[
                  const SizedBox(height: 12),
                  const LinearProgressIndicator(),
                ],
                if (_output.isNotEmpty) ...[
                  const SizedBox(height: 12),
                  Card(
                    child: Padding(
                      padding: const EdgeInsets.all(12),
                      child: SelectableText(
                        _output,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                        ),
                      ),
                    ),
                  ),
                ],
                const SizedBox(height: 12),
                ExpansionTile(
                  title: const Text('Preview Generated OpenWrt Script'),
                  children: [
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.all(12),
                      color: Theme.of(context)
                          .colorScheme
                          .surfaceContainerHighest,
                      child: SelectableText(
                        script,
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                        ),
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
