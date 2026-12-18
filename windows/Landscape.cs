using System;
using System.Windows;
using System.Windows.Media;

internal static class Landscape {
    internal static Color Tint(string color) {
        return (Color)ColorConverter.ConvertFromString(color);
    }

    internal static SolidColorBrush Ink(string color) {
        var brush = new SolidColorBrush(Tint(color));
        brush.Freeze();
        return brush;
    }

    static LinearGradientBrush Fade(string from, string to) {
        return new LinearGradientBrush(Tint(from), Tint(to), 90);
    }

    internal static Brush Draw() {
        var group = new DrawingGroup();
        Rect rect = new Rect(0, 0, 382, 552);
        var random = new Random(81);
        group.ClipGeometry = new RectangleGeometry(rect);
        using (DrawingContext dc = group.Open()) {
            var sky = Fade("#16172E", "#FFB274");
            sky.GradientStops.Add(new GradientStop(Tint("#684770"), .36));
            sky.GradientStops.Add(new GradientStop(Tint("#DA7475"), .54));
            dc.DrawRectangle(sky, null, rect);
            var glow = new RadialGradientBrush(Tint("#FFFFC570"), Tint("#00FF8248"));
            dc.DrawEllipse(glow, null, new Point(268, 285), 203, 203);
            Brush star = Ink("#88FFE4C8");
            for (int i = 0; i < 95; i++) {
                double r = .25 + random.NextDouble() * .76;
                dc.DrawEllipse(star, null, new Point(random.Next(382), random.Next(214)), r, r);
            }
            dc.DrawEllipse(Fade("#FFF2BE", "#FFA96C"), null, new Point(268, 285), 59, 59);
            Brush bird = Ink("#35233E");
            dc.DrawGeometry(bird, null, Geometry.Parse("M149,260 Q155,260 157,264 Q160,259 166,259 Q161,261 157,267 Z M175,246 Q179,246 181,249 Q183,245 187,245 L181,251 Z M190,258 Q194,258 196,261 Q198,257 202,257 L196,263 Z"));
            string[] colors = { "#BE6877", "#955377", "#6F436B", "#482F56", "#2B2545", "#15182A" };
            for (int i = 0; i < colors.Length; i++) {
                var hill = new StreamGeometry();
                using (var path = hill.Open()) {
                    path.BeginFigure(new Point(0, 552), true, true);
                    double rough = 0;
                    for (int x = 0; x <= 382; x++) {
                        rough = .87*rough + (random.NextDouble()-.5)*3.1;
                        double y = 309 + 25*i + rough + 18*Math.Sin(x*.022+i*1.6) + 6*Math.Cos(x*.055+.5*i);
                        path.LineTo(new Point(x,y), true, false);
                        if (i < 3 || x%3 != 0) continue;
                        double tree = 4+(i-2)*random.NextDouble()*10;
                        for (int k = 0; k < 4; k++) {
                            double ty = y-.19*k*tree, tw = tree*(.17-.03*k);
                            path.LineTo(new Point(x-tw, ty),true,false);
                            path.LineTo(new Point(x, ty-.4*tree),true,false);
                            path.LineTo(new Point(x+tw, ty),true,false);
                            path.LineTo(new Point(x, ty),true,false);
                        }
                        path.LineTo(new Point(x,y),true,false);
                    }
                    path.LineTo(new Point(382,552), true,false);
                }
                dc.DrawGeometry(Ink(colors[i]), null, hill);
            }
            dc.DrawRectangle(Fade("#0010111C", "#FF10111C"), null, new Rect(0,348,382,204));
        }
        var result = new DrawingBrush(group) { Stretch = Stretch.Fill };
        result.Freeze();
        return result;
    }
}
