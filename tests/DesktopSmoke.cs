// Compiled only by windows/build-ui.ps1 -Smoke. No desktop capture, LAN or audio devices.
using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;

internal sealed partial class Desktop {
    void Render(string name) {
        root.Measure(new Size(900, 552));
        root.Arrange(new Rect(0, 0, 900, 552));
        root.UpdateLayout();
        var bitmap = new RenderTargetBitmap(900, 552, 96, 96, PixelFormats.Pbgra32);
        bitmap.Render(root);
        var png = new PngBitmapEncoder();
        png.Frames.Add(BitmapFrame.Create(bitmap));
        using (var file = File.Create(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, name))) png.Save(file);
    }

    static int ReadFrames(TcpListener server) {
        using (var peer = server.AcceptTcpClient())
        using (var stream = peer.GetStream())
        using (var reader = new BinaryReader(stream)) {
            peer.ReceiveTimeout = 9000;
            byte[] handshake = reader.ReadBytes(15);
            if (System.Text.Encoding.ASCII.GetString(handshake,0,10) != "TLK2654321" ||
                handshake[10]*256 + handshake[11] != 1920 ||
                handshake[12]*256 + handshake[13] != 1080 || handshake[14] != 60)
                throw new Exception("Invalid handshake");
            stream.WriteByte(6);
            int count = 0;
            while (true) {
                byte[] header = reader.ReadBytes(16);
                if (header.Length == 0) break;
                if (header.Length != 16) throw new Exception("Incomplete header");
                int length = IPAddress.NetworkToHostOrder(BitConverter.ToInt32(header, 0));
                if (BitConverter.ToInt32(header,4) != 0 || length < 1 || length > 1048576)
                    throw new Exception("Unexpected media packet");
                if (reader.ReadBytes(length).Length != length) break;
                count++;
            }
            return count;
        }
    }

    internal static async Task<string> Smoke() {
        var view = new Desktop();
        view.Render("windows.png");
        view.host.Text = "127.0.0.1";
        view.pin.Text = "1234";
        view.StartCast(true);
        if (view.active != null || !view.Label("Notice").Text.Contains("шесть")) throw new Exception("Code validation failed");
        view.pin.Text = "654321";
        view.Get<RadioButton>("Silent").IsChecked = true;
        if (view.Label("Notice").Text.Contains("шесть")) throw new Exception("Stale code error");
        view.Render("windows-code.png");
        var server = new TcpListener(IPAddress.Loopback, 8765);
        server.ExclusiveAddressUse = true;
        server.Start();
        try {
            // A rejected code must return to the form without starting capture.
            var rejected = server.AcceptTcpClientAsync();
            view.StartCast(true);
            if (await Task.WhenAny(rejected, Task.Delay(4000)) != rejected) throw new Exception("Worker timeout");
            using (var peer = await rejected) {
                peer.ReceiveTimeout = 3000;
                var stream = peer.GetStream();
                if (new BinaryReader(stream).ReadBytes(15).Length != 15) throw new Exception("Missing greeting");
                stream.WriteByte(21);
            }
            for (int i=0; i<80 && view.active != null; i++) await Task.Delay(50);
            if (view.active != null || view.pin.Text.Length != 0 || !view.Label("Notice").Text.Contains("отклонил"))
                throw new Exception("Rejected code did not clear the form");
            view.pin.Text = "654321";
            var pending = server.AcceptTcpClientAsync();
            view.StartCast(true);
            if (await Task.WhenAny(pending, Task.Delay(4000)) != pending) throw new Exception("Worker timeout");
            using (var peer = await pending) {
                view.EndCast();
                for (int i=0; i<40 && view.active != null; i++) await Task.Delay(50);
                if (view.active != null) throw new Exception("Delayed cancellation during handshake");
            }
            view.pin.Text = "654321";
            var reading = Task.Run(() => ReadFrames(server));
            view.StartCast(true);
            var deadline = Stopwatch.StartNew();
            while (!view.Label("Rate").Text.Contains("отправка") && deadline.ElapsedMilliseconds < 12000) {
                if (view.active == null) throw new Exception(view.Label("Notice").Text);
                await Task.Delay(50);
            }
            if (!view.clock.IsRunning || !view.Label("Rate").Text.Contains("отправка")) throw new Exception("Missing video or stats");
            view.Render("windows-live.png");
            view.EndCast();
            deadline.Restart();
            while (view.active != null && deadline.ElapsedMilliseconds < 5000) await Task.Delay(50);
            if (view.active != null || view.pin.Text.Length != 0 || view.clock.IsRunning)
                throw new Exception("Stop did not complete");
            int frames = await reading;
            if (frames < 3) throw new Exception("Missing frames");
            return "OK, 1080p60 negotiated, frames: " + frames + ". UI validation, rejection, cancellation, status, stop, PIN clearing passed.";
        } finally {
            view.EndCast();
            server.Stop();
        }
    }
}

internal static class DesktopSmoke {
    [STAThread]
    public static void Main() {
        var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
        app.Startup += async (s,e) => {
            var output = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "desktop-test.txt");
            try {
                string result = await Desktop.Smoke();
                File.WriteAllText(output, result);
                app.Shutdown(0);
            } catch (Exception ex) {
                File.WriteAllText(output, ex.ToString());
                app.Shutdown(1);
            }
        };
        Environment.ExitCode = app.Run();
    }
}
