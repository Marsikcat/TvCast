using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Markup;
using System.Windows.Media;
using System.Windows.Threading;

internal sealed partial class Desktop {
    readonly Grid root;
    readonly TextBox host, pin;
    readonly Button search, stop;
    readonly Popup choices;
    readonly ListBox devices;
    readonly Border[] cells = new Border[6];
    readonly DispatcherTimer timer = new DispatcherTimer();
    readonly Stopwatch clock = new Stopwatch();
    readonly string engine = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "TvCast-Windows.exe");
    Window window;
    Process active;
    bool stopping, closing;
    int discovery;

    [STAThread]
    public static void Main() {
        try {
            var app = new Application();
            var view = new Desktop();
            app.Run(view.CreateWindow());
        } catch (Exception ex) {
            MessageBox.Show(ex.GetBaseException().Message, "Экран на ТВ", MessageBoxButton.OK, MessageBoxImage.Error);
        }
    }

    T Get<T>(string name) where T : class { return (T)root.FindName(name); }
    TextBlock Label(string name) { return Get<TextBlock>(name); }

    Desktop() {
        using (var markup = Assembly.GetExecutingAssembly().GetManifestResourceStream("CastUI.xaml")) {
            root = (Grid)XamlReader.Load(markup);
        }
        Get<Border>("Landscape").Background = Landscape.Draw();
        host = Get<TextBox>("Address");
        pin = Get<TextBox>("Code");
        search = Get<Button>("Search");
        stop = Get<Button>("Stop");
        choices = Get<Popup>("Choices");
        devices = Get<ListBox>("Devices");
        Grid boxes = Get<Grid>("Cells");
        for (int i = 0; i < 6; i++) {
            boxes.ColumnDefinitions.Add(new ColumnDefinition());
            var digit = new TextBlock { FontSize = 32, FontFamily = new FontFamily("Segoe UI Semibold"),
                HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
            cells[i] = new Border { CornerRadius = new CornerRadius(12), BorderThickness = new Thickness(1),
                Background = Landscape.Ink("#10111C"), Child = digit,
                Margin = new Thickness(i == 0 ? 0 : (i == 3 ? 9 : 4), 0, i == 5 ? 0 : (i == 2 ? 9 : 4), 0) };
            Grid.SetColumn(cells[i], i);
            boxes.Children.Add(cells[i]);
        }
        pin.PreviewTextInput += (s,e) => e.Handled = Regex.IsMatch(e.Text, "[^0-9]");
        DataObject.AddPastingHandler(pin, (s,e) => {
            var text = e.DataObject.GetData(DataFormats.UnicodeText) as string;
            e.CancelCommand();
            if (text == null) return;
            text = Regex.Replace(text, @"[\s-]", "");
            if (Regex.IsMatch(text, "^[0-9]{6}$")) {
                pin.Text = text;
                pin.CaretIndex = text.Length;
            }
        });
        pin.PreviewMouseLeftButtonDown += (s,e) => {
            pin.Focus();
            int col = (int)(6 * e.GetPosition(pin).X / Math.Max(1, pin.ActualWidth));
            pin.CaretIndex = Math.Max(0, Math.Min(pin.Text.Length, col));
            if (pin.CaretIndex < pin.Text.Length) pin.Select(pin.CaretIndex, 1);
            e.Handled = true;
        };
        pin.SelectionChanged += (s,e) => DrawDigits();
        pin.TextChanged += (s,e) => { DrawDigits(); UpdateHint(); };
        pin.IsKeyboardFocusedChanged += (s,e) => DrawDigits();
        host.TextChanged += (s,e) => {
            Label("Placeholder").Visibility = host.Text.Length > 0 ? Visibility.Hidden : Visibility.Visible;
            UpdateHint();
        };
        host.IsKeyboardFocusedChanged += (s,e) => Get<Border>("AddressBorder").BorderBrush =
            Landscape.Ink(host.IsKeyboardFocused ? "#FFAA76" : "#3A3A4C");
        devices.SelectionChanged += (s,e) => {
            var item = devices.SelectedItem as ListBoxItem;
            if (item != null) Choose((string)item.Tag, (string)item.ToolTip);
        };
        search.Click += (s,e) => Discover(true);
        Get<Button>("Start").Click += (s,e) => StartCast(false);
        stop.Click += (s,e) => EndCast();
        timer.Interval = TimeSpan.FromSeconds(1);
        timer.Tick += (s,e) => Label("Duration").Text = clock.Elapsed.ToString(
            clock.Elapsed.TotalHours >= 1 ? @"hh\:mm\:ss" : @"mm\:ss");
        DrawDigits();
    }

    Window CreateWindow() {
        var work = SystemParameters.WorkArea;
        double scale = Math.Max(.3, Math.Min(1, Math.Min((work.Width-24)/900, (work.Height-56)/552)));
        window = new Window {
            Title = "Экран на ТВ", ResizeMode = ResizeMode.CanMinimize,
            SizeToContent = SizeToContent.WidthAndHeight, WindowStartupLocation = WindowStartupLocation.CenterScreen,
            Content = new Viewbox { Width = 900*scale, Height = 552*scale, Child = root },
            Background = Landscape.Ink("#171724")
        };
        window.Loaded += (s,e) => Discover(false);
        window.PreviewKeyDown += (s,e) => {
            if (e.Key != Key.Escape) return;
            if (choices.IsOpen) choices.IsOpen = false;
            else if (active != null) EndCast();
        };
        window.Closing += (s,e) => {
            discovery++;
            if (active == null) return;
            e.Cancel = true;
            closing = true;
            EndCast();
        };
        return window;
    }

    void DrawDigits() {
        for (int i=0; i<6; i++) {
            bool selected = pin.IsKeyboardFocused && (pin.SelectionLength > 0
                ? i >= pin.SelectionStart && i < pin.SelectionStart + pin.SelectionLength
                : i == Math.Min(5, pin.CaretIndex));
            cells[i].BorderBrush = Landscape.Ink(selected ? "#FFAA76" : "#3A3A4C");
            TextBlock digit = (TextBlock)cells[i].Child;
            digit.Text = i < pin.Text.Length ? pin.Text[i].ToString() : (selected ? "│" : "•");
            digit.FontSize = i < pin.Text.Length ? 32 : 20;
            digit.Foreground = Landscape.Ink(i < pin.Text.Length ? "#FFFBF9" : (selected ? "#FFAA76" : "#69677D"));
        }
    }

    void Message(string message, bool error) {
        TextBlock notice = Label("Notice");
        notice.Text = message;
        notice.ToolTip = message;
        notice.Foreground = Landscape.Ink(error ? "#FFB28C" : "#BBBACB");
    }

    void UpdateHint() {
        if (active != null) return;
        if (!IsAddress(host.Text.Trim())) Message("Укажите IP-адрес с экрана ТВ", false);
        else if (pin.Text.Length == 6) Message("Выберите режим звука и начните трансляцию", false);
        else Message("Введите шестизначный код с телевизора", false);
    }

    Process Worker(string args) {
        if (!File.Exists(engine)) throw new FileNotFoundException("Поместите TvCast-Windows.exe рядом с приложением.");
        return new Process { StartInfo = new ProcessStartInfo {
            FileName = engine, Arguments = args, WorkingDirectory = AppDomain.CurrentDomain.BaseDirectory,
            UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8, StandardErrorEncoding = Encoding.UTF8
        }};
    }

    static bool IsAddress(string address) {
        IPAddress ip;
        return Regex.IsMatch(address, @"^([0-9]{1,3}\.){3}[0-9]{1,3}$") &&
            IPAddress.TryParse(address, out ip) && ip.ToString() == address;
    }

    async void Discover(bool requested) {
        int attempt = ++discovery;
        string original = host.Text;
        search.IsEnabled = false;
        choices.IsOpen = false;
        Message("Поиск телевизора в локальной сети…", false);
        try {
            var found = new List<string[]>();
            using (var p = Worker("-discover")) {
                p.Start();
                string line;
                while ((line = await p.StandardOutput.ReadLineAsync()) != null) {
                    var fields = line.Split('\t');
                    if (fields.Length == 2 && IsAddress(fields[0])) found.Add(fields);
                }
            }
            if (attempt != discovery || active != null) return;
            if (host.Text != original || (!requested && pin.Text.Length > 0)) {
                Message("Проверьте адрес и код с экрана ТВ", false);
            } else if (found.Count == 0) {
                Message("ТВ не найден. Введите IP-адрес с экрана телевизора.", false);
            } else if (found.Count == 1) {
                Choose(found[0][0], found[0][1]);
            } else {
                devices.Items.Clear();
                foreach (var tv in found)
                    devices.Items.Add(new ListBoxItem { Tag = tv[0], ToolTip = tv[1], Padding = new Thickness(7),
                        Content = tv[1] + "   " + tv[0], Foreground = Brushes.White });
                Message("Выберите телевизор из списка", false);
                choices.IsOpen = true;
            }
        } catch (Exception e) {
            if (attempt == discovery) Message(e.Message, true);
        } finally {
            if (attempt == discovery) search.IsEnabled = true;
        }
    }

    void Choose(string address, string name) {
        choices.IsOpen = false;
        host.Text = address;
        Message(name + "   ·   Введите код с экрана ТВ", false);
        pin.Focus();
        pin.SelectAll();
    }

    void ShowSession(bool enabled) {
        Get<StackPanel>("Form").Visibility = enabled ? Visibility.Collapsed : Visibility.Visible;
        Get<StackPanel>("Playing").Visibility = enabled ? Visibility.Visible : Visibility.Collapsed;
        Label("Headline").Text = enabled ? "Трансляция\nс компьютера" : "Покажите экран\nна телевизоре";
        Label("Instruction").Text = enabled ? "Можно свернуть окно.\nЧтобы завершить показ, нажмите\nкнопку остановки или Esc."
            : "Откройте «Экран по сети» на ТВ.\nПодключите телевизор и компьютер\nк одной сети.";
        if (!enabled) return;
        Label("Destination").Text = "Телевизор   ·   " + host.Text;
        Label("LiveHeading").Text = "Подключение…";
        Label("Duration").Text = "00:00";
        Label("Rate").Text = "Ожидание первого кадра";
        Label("AudioStatus").Text = Get<RadioButton>("Silent").IsChecked == true ? "Без звука" :
            (Get<RadioButton>("Both").IsChecked == true ? "Звук на ТВ и ПК" : "Звук только на ТВ");
        stop.Content = "Отменить";
        stop.IsEnabled = true;
        stop.Focus();
    }

    void OnOutput(Process source, string line) {
        if (active != source || stopping) return;
        if (line == "UI_STARTED") {
            clock.Restart();
            timer.Start();
            Label("LiveHeading").Text = "Идёт трансляция";
            Label("Rate").Text = "1920 × 1080   ·   до 60 кадров/с";
            stop.Content = "Остановить трансляцию";
        } else if (line.StartsWith("UI_FPS ")) {
            Label("Rate").Text = "1920 × 1080   ·   отправка " + line.Substring(7) + " кадров/с";
        }
    }

    async void StartCast(bool synthetic) {
        if (active != null) return;
        string address = host.Text.Trim();
        if (!IsAddress(address)) {
            Message("Введите IP-адрес с экрана ТВ", true);
            host.Focus();
            return;
        }
        if (!Regex.IsMatch(pin.Text, "^[0-9]{6}$")) {
            Message("Введите все шесть цифр с телевизора", true);
            pin.Focus();
            return;
        }
        discovery++;
        search.IsEnabled = true;
        choices.IsOpen = false;
        string args = synthetic ? "-ui -test -mute" : "-ui" + (Get<RadioButton>("Silent").IsChecked == true ?
            " -mute" : (Get<RadioButton>("Both").IsChecked == true ? " -local-audio" : ""));
        string error = null;
        Process p = null;
        try {
            p = Worker(args);
            p.OutputDataReceived += (s,e) => {
                if (e.Data != null) root.Dispatcher.BeginInvoke(new Action(() => OnOutput(p, e.Data)));
            };
            p.ErrorDataReceived += (s,e) => {
                if (!String.IsNullOrWhiteSpace(e.Data)) error = e.Data;
            };
            p.Start();
            active = p;
            p.BeginOutputReadLine();
            p.BeginErrorReadLine();
            // The one-time code is never placed on the command line.
            byte[] handshake = Encoding.ASCII.GetBytes(address + "\n" + pin.Text + "\n");
            p.StandardInput.BaseStream.Write(handshake, 0, handshake.Length);
            p.StandardInput.BaseStream.Flush();
            pin.Clear();
            ShowSession(true);
            await Task.Run((Action)p.WaitForExit);
            if (stopping || p.ExitCode == 0) error = null;
            else if (String.IsNullOrEmpty(error)) error = "Не удалось запустить трансляцию";
        } catch (Exception ex) {
            error = ex.Message;
            if (active != null) {
                EndCast();
                p.WaitForExit();
            }
        } finally {
            if (p != null) p.Dispose();
            active = null;
            stopping = false;
            timer.Stop();
            clock.Reset();
            ShowSession(false);
            if (error != null) {
                if (error.StartsWith("Не удалось подключиться к ТВ")) error = "ТВ недоступен. Проверьте адрес и подключение к сети.";
                else if (error.StartsWith("Телевизор отклонил")) error = "ТВ отклонил подключение. Проверьте код на экране.";
                else if (error.StartsWith("Телевизор закрыл")) error = "ТВ завершил показ. Для подключения введите новый код.";
                else if (error.StartsWith("Телевизор не подтвердил")) error = "Телевизор не ответил. Снова откройте «Экран по сети».";
            }
            Message(error ?? "Трансляция завершена. Введите новый код с ТВ.", error != null);
            pin.Focus();
            if (closing) window.Close();
        }
    }

    void EndCast() {
        if (stopping || active == null) return;
        stopping = true;
        stop.IsEnabled = false;
        stop.Content = "Остановка…";
        try { active.StandardInput.Close(); } catch (IOException) { }
    }
}
