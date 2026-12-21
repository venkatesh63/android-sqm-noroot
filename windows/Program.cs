using System.Diagnostics;
using System.Runtime.InteropServices;

namespace ActCakeWindows;

[StructLayout(LayoutKind.Sequential)]
public struct CakeStats
{
    public ulong DownBytes;
    public ulong UpBytes;
    public ulong DownDrops;
    public ulong UpDrops;
    public ulong ActiveFlows;
    public int Running;
}

internal static class NativeEngine
{
    [DllImport("cake_engine.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int cake_start(double downMbps, double upMbps, double pct, int rttMs, int overhead);

    [DllImport("cake_engine.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void cake_update(double downMbps, double upMbps, double pct, int rttMs, int overhead);

    [DllImport("cake_engine.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void cake_stop();

    [DllImport("cake_engine.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void cake_get_stats(out CakeStats stats);
}

public class MainForm : Form
{
    private readonly NumericUpDown _downBox = new() { Minimum = 1, Maximum = 10000, DecimalPlaces = 1, Value = 300, Width = 110 };
    private readonly NumericUpDown _upBox = new() { Minimum = 1, Maximum = 10000, DecimalPlaces = 1, Value = 300, Width = 110 };
    private readonly TrackBar _pctSlider = new() { Minimum = 85, Maximum = 99, Value = 96, TickFrequency = 1, Width = 320 };
    private readonly Label _pctLabel = new() { AutoSize = true };
    private readonly NumericUpDown _rttBox = new() { Minimum = 10, Maximum = 1000, Value = 100, Width = 110 };
    private readonly NumericUpDown _overheadBox = new() { Minimum = 0, Maximum = 128, Value = 18, Width = 110 };
    private readonly CheckBox _disableOffloadCheck = new() { Text = "Disable Windows NIC Flow Offloading (LSO/RSC/USO) + Enable ECN", Checked = true, AutoSize = true };
    private readonly Button _startBtn = new() { Text = "Start Shaping", Width = 140, Height = 38 };
    private readonly Button _updateBtn = new() { Text = "Update Live", Width = 120, Height = 38, Enabled = false };
    private readonly Button _stopBtn = new() { Text = "Stop", Width = 100, Height = 38, Enabled = false };
    private readonly Button _restoreOffloadBtn = new() { Text = "Restore NIC Offloads", Width = 170, Height = 32 };
    private readonly Label _statusLabel = new() { Text = "Status: Stopped", AutoSize = true };
    private readonly Label _statsLabel = new() { Text = "Down: 0.00 Mbps | Up: 0.00 Mbps | Drops: 0 / 0 | Flows: 0", AutoSize = true };

    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 1000 };
    private ulong _lastDownBytes;
    private ulong _lastUpBytes;

    public MainForm()
    {
        Text = "ACT CAKE Network Shaper — Windows 11";
        Size = new Size(560, 440);
        FormBorderStyle = FormBorderStyle.FixedDialog;
        MaximizeBox = false;
        BackColor = Color.FromArgb(24, 28, 32);
        ForeColor = Color.WhiteSmoke;
        Font = new Font("Segoe UI", 9.5f);

        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            Padding = new Padding(16),
            ColumnCount = 2,
            RowCount = 9,
            AutoSize = true
        };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));

        layout.Controls.Add(new Label { Text = "Provisioned Download (Mbps):", AutoSize = true, Margin = new Padding(0, 6, 0, 4) }, 0, 0);
        layout.Controls.Add(_downBox, 1, 0);

        layout.Controls.Add(new Label { Text = "Provisioned Upload (Mbps):", AutoSize = true, Margin = new Padding(0, 6, 0, 4) }, 0, 1);
        layout.Controls.Add(_upBox, 1, 1);

        layout.Controls.Add(_pctLabel, 0, 2);
        layout.SetColumnSpan(_pctLabel, 2);

        layout.Controls.Add(_pctSlider, 0, 3);
        layout.SetColumnSpan(_pctSlider, 2);

        layout.Controls.Add(new Label { Text = "RTT (ms) [CoDel interval]:", AutoSize = true, Margin = new Padding(0, 6, 0, 4) }, 0, 4);
        layout.Controls.Add(_rttBox, 1, 4);

        layout.Controls.Add(new Label { Text = "Packet Overhead (bytes, IPoE=18):", AutoSize = true, Margin = new Padding(0, 6, 0, 4) }, 0, 5);
        layout.Controls.Add(_overheadBox, 1, 5);

        layout.Controls.Add(_disableOffloadCheck, 0, 6);
        layout.SetColumnSpan(_disableOffloadCheck, 2);

        var btnFlow = new FlowLayoutPanel { Dock = DockStyle.Fill, AutoSize = true, Margin = new Padding(0, 10, 0, 6) };
        StyleButton(_startBtn, Color.FromArgb(0, 137, 123));
        StyleButton(_updateBtn, Color.FromArgb(55, 71, 79));
        StyleButton(_stopBtn, Color.FromArgb(183, 28, 28));
        StyleButton(_restoreOffloadBtn, Color.FromArgb(45, 52, 60));
        btnFlow.Controls.AddRange(new Control[] { _startBtn, _updateBtn, _stopBtn });
        layout.Controls.Add(btnFlow, 0, 7);
        layout.SetColumnSpan(btnFlow, 2);

        var footer = new FlowLayoutPanel { FlowDirection = FlowDirection.TopDown, AutoSize = true };
        footer.Controls.Add(_statusLabel);
        footer.Controls.Add(_statsLabel);
        footer.Controls.Add(_restoreOffloadBtn);
        layout.Controls.Add(footer, 0, 8);
        layout.SetColumnSpan(footer, 2);

        Controls.Add(layout);

        _downBox.ValueChanged += (_, _) => RefreshPctLabel();
        _upBox.ValueChanged += (_, _) => RefreshPctLabel();
        _pctSlider.ValueChanged += (_, _) => RefreshPctLabel();
        _startBtn.Click += (_, _) => StartShaper();
        _updateBtn.Click += (_, _) => UpdateShaper();
        _stopBtn.Click += (_, _) => StopShaper();
        _restoreOffloadBtn.Click += (_, _) => SetOffloads(enable: true);

        _timer.Tick += (_, _) => PollStats();
        FormClosing += (_, _) => NativeEngine.cake_stop();

        RefreshPctLabel();
    }

    private static void StyleButton(Button b, Color bg)
    {
        b.FlatStyle = FlatStyle.Flat;
        b.BackColor = bg;
        b.ForeColor = Color.White;
        b.FlatAppearance.BorderSize = 0;
    }

    private void RefreshPctLabel()
    {
        double pct = _pctSlider.Value;
        double d = (double)_downBox.Value * pct / 100.0;
        double u = (double)_upBox.Value * pct / 100.0;
        _pctLabel.Text = $"Shaper Limit: {pct:0}% (ACT target 95%–97%)  ->  Down: {d:0.0} Mbps | Up: {u:0.0} Mbps";
    }

    private void SetOffloads(bool enable)
    {
        string cmd = enable
            ? "Enable-NetAdapterLso -Name '*' -ErrorAction SilentlyContinue; Enable-NetAdapterRsc -Name '*' -ErrorAction SilentlyContinue"
            : "Disable-NetAdapterLso -Name '*' -ErrorAction SilentlyContinue; Disable-NetAdapterRsc -Name '*' -ErrorAction SilentlyContinue; netsh int tcp set global ecncapability=enabled | Out-Null";
        try
        {
            var psi = new ProcessStartInfo("powershell.exe", $"-NoProfile -ExecutionPolicy Bypass -Command \"{cmd}\"")
            {
                UseShellExecute = false,
                CreateNoWindow = true
            };
            using var p = Process.Start(psi);
            p?.WaitForExit(5000);
            _statusLabel.Text = enable ? "Status: NIC offloads restored" : "Status: NIC offloads disabled + ECN enabled";
        }
        catch (Exception ex)
        {
            _statusLabel.Text = $"Offload command error: {ex.Message}";
        }
    }

    private void StartShaper()
    {
        if (_disableOffloadCheck.Checked) SetOffloads(enable: false);
        int rc = NativeEngine.cake_start(
            (double)_downBox.Value,
            (double)_upBox.Value,
            _pctSlider.Value,
            (int)_rttBox.Value,
            (int)_overheadBox.Value);
        if (rc != 0)
        {
            MessageBox.Show($"Failed to start WinDivert engine (Win32 error {rc}). Run as Administrator and ensure WinDivert64.sys is next to the EXE.", "Error", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return;
        }
        _lastDownBytes = 0;
        _lastUpBytes = 0;
        _startBtn.Enabled = false;
        _updateBtn.Enabled = true;
        _stopBtn.Enabled = true;
        _statusLabel.Text = "Status: Running (WinDivert L3 DRR + CoDel)";
        _timer.Start();
    }

    private void UpdateShaper()
    {
        NativeEngine.cake_update(
            (double)_downBox.Value,
            (double)_upBox.Value,
            _pctSlider.Value,
            (int)_rttBox.Value,
            (int)_overheadBox.Value);
        _statusLabel.Text = "Status: Running (live settings updated)";
    }

    private void StopShaper()
    {
        _timer.Stop();
        NativeEngine.cake_stop();
        _startBtn.Enabled = true;
        _updateBtn.Enabled = false;
        _stopBtn.Enabled = false;
        _statusLabel.Text = "Status: Stopped";
    }

    private void PollStats()
    {
        NativeEngine.cake_get_stats(out CakeStats st);
        double downMbps = ((st.DownBytes - _lastDownBytes) * 8.0) / 1e6;
        double upMbps = ((st.UpBytes - _lastUpBytes) * 8.0) / 1e6;
        _lastDownBytes = st.DownBytes;
        _lastUpBytes = st.UpBytes;
        _statsLabel.Text = $"Down: {downMbps:0.00} Mbps | Up: {upMbps:0.00} Mbps | CoDel Drops (D/U): {st.DownDrops} / {st.UpDrops} | Active Flows: {st.ActiveFlows}";
    }
}

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();
        Application.Run(new MainForm());
    }
}
