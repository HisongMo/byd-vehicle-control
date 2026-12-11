package com.qcby.vehiclecontrol;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

final class Ui {
    static final int BACKGROUND = 0xff0d141b;
    static final int PANEL = 0xff17232d;
    static final int EDGE = 0xff2b3a46;
    static final int TEXT = 0xfff2f4ee;
    static final int MUTED = 0xffa2b2bf;
    static final int ACCENT = 0xfff6bd77;
    static final int GREEN = 0xff9cdbc1;
    static final int ERROR = 0xffffa698;

    private final Context context;

    Ui(Context context) {
        this.context = context;
    }

    int dp(float amount) {
        return Math.round(amount * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    LinearLayout row() {
        LinearLayout result = new LinearLayout(context);
        result.setOrientation(LinearLayout.HORIZONTAL);
        result.setGravity(Gravity.CENTER_VERTICAL);
        return result;
    }

    TextView text(CharSequence label, int size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setLineSpacing(dp(3), 1);
        return view;
    }

    GradientDrawable background(int fill, int stroke, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(fill);
        result.setCornerRadius(dp(radius));
        if (stroke != 0) result.setStroke(dp(1), stroke);
        return result;
    }

    void interactive(View view, int fill, int stroke, int radius, Runnable action) {
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x30ffffff),
                background(fill, stroke, radius), background(Color.WHITE, 0, radius)));
        view.setFocusable(true);
        view.setOnClickListener(ignored -> action.run());
    }

    TextView button(String title, boolean primary, Runnable action) {
        TextView view = text(title, 14, primary ? BACKGROUND : TEXT, true);
        view.setGravity(Gravity.CENTER);
        view.setMinimumHeight(dp(48));
        view.setPadding(dp(15), dp(9), dp(15), dp(9));
        interactive(view, primary ? ACCENT : PANEL, primary ? 0 : EDGE, 13, action);
        return view;
    }

    LinearLayout card() {
        LinearLayout view = column();
        view.setBackground(background(PANEL, EDGE, 20));
        view.setPadding(dp(16), dp(16), dp(16), dp(16));
        return view;
    }

    void gap(LinearLayout parent, int height) {
        parent.addView(new View(context), new LinearLayout.LayoutParams(1, dp(height)));
    }

    void space(LinearLayout parent, int width) {
        parent.addView(new View(context), new LinearLayout.LayoutParams(dp(width), 1));
    }

    void divider(LinearLayout parent) {
        View line = new View(context);
        line.setBackgroundColor(EDGE);
        parent.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));
    }

    void split(LinearLayout parent, View first, View second, int margin) {
        parent.addView(first, new LinearLayout.LayoutParams(0, -2, 1));
        space(parent, margin);
        parent.addView(second, new LinearLayout.LayoutParams(0, -2, 1));
    }

    View icon(String kind, int color) {
        return new Icon(context, kind, color);
    }

    View gauge(Double charge) {
        return new Gauge(context, charge);
    }

    private static final class Gauge extends View {
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Double charge;

        Gauge(Context context, Double charge) {
            super(context);
            this.charge = charge;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            canvas.save();
            canvas.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
            canvas.scale(size / 100f, size / 100f);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeCap(Paint.Cap.ROUND);
            brush.setStrokeWidth(6f);
            brush.setColor(EDGE);
            canvas.drawArc(11, 11, 89, 89, 132, 276, false, brush);
            if (charge != null) {
                brush.setColor(GREEN);
                float sweep = (float) Math.min(100, Math.max(0, charge)) * 2.76f;
                canvas.drawArc(11, 11, 89, 89, 132, sweep, false, brush);
            }
            brush.setColor(0xff435460);
            brush.setStrokeWidth(1);
            for (int tick = 0; tick <= 12; tick++) {
                double angle = Math.toRadians(132 + 23 * tick);
                float x = (float) Math.cos(angle);
                float y = (float) Math.sin(angle);
                canvas.drawLine(50 + 29 * x, 50 + 29 * y, 50 + 32 * x, 50 + 32 * y, brush);
            }
            brush.setColor(charge == null ? MUTED : GREEN);
            brush.setStrokeWidth(2);
            canvas.drawRoundRect(35, 42, 63, 58, 3, 3, brush);
            canvas.drawLine(66, 47, 66, 53, brush);
            Path bolt = new Path();
            bolt.moveTo(50, 45);
            bolt.lineTo(46, 50);
            bolt.lineTo(51, 50);
            bolt.lineTo(48, 55);
            canvas.drawPath(bolt, brush);
            canvas.restore();
        }
    }

    private static final class Icon extends View {
        private final String kind;
        private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);

        Icon(Context context, String kind, int color) {
            super(context);
            this.kind = kind;
            brush.setColor(color);
            brush.setStyle(Paint.Style.STROKE);
            brush.setStrokeWidth(1.65f);
            brush.setStrokeCap(Paint.Cap.ROUND);
            brush.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            int width = getWidth() - getPaddingLeft() - getPaddingRight();
            int height = getHeight() - getPaddingTop() - getPaddingBottom();
            float size = Math.min(width, height);
            canvas.save();
            canvas.translate(getPaddingLeft() + (width - size) / 2f, getPaddingTop() + (height - size) / 2f);
            canvas.scale(size / 24f, size / 24f);
            switch (kind) {
                case "overview" -> {
                    canvas.drawRoundRect(3, 4, 21, 20, 4, 4, brush);
                    line(canvas, 6, 13, 9, 13, 11, 8, 14, 16, 16, 11, 18, 11);
                }
                case "bluetooth" -> line(canvas, 7, 7, 17, 17, 12, 22, 12, 2, 17, 7, 7, 17);
                case "settings" -> {
                    line(canvas, 4, 6, 20, 6);
                    line(canvas, 4, 12, 20, 12);
                    line(canvas, 4, 18, 20, 18);
                    knob(canvas, 9, 6);
                    knob(canvas, 15, 12);
                    knob(canvas, 10, 18);
                }
                case "lock", "unlock" -> {
                    canvas.drawRoundRect(5, 10, 19, 21, 2, 2, brush);
                    if (kind.equals("lock")) {
                        canvas.drawArc(8, 3, 16, 12, 180, 180, false, brush);
                        line(canvas, 8, 7, 8, 10);
                        line(canvas, 16, 7, 16, 10);
                    } else {
                        canvas.drawArc(8, 3, 16, 12, 180, 180, false, brush);
                        line(canvas, 8, 7, 8, 10);
                    }
                    line(canvas, 12, 14, 12, 17);
                }
                case "power" -> {
                    canvas.drawArc(4, 4, 20, 20, -40, 260, false, brush);
                    line(canvas, 12, 2, 12, 11);
                }
                case "bolt" -> line(canvas, 14, 2, 6, 13, 11, 13, 10, 22, 18, 10, 13, 10, 14, 2);
                default -> {
                    line(canvas, 3, 15, 4, 11, 7, 6, 17, 6, 20, 11, 21, 15, 21, 17, 3, 17, 3, 15);
                    line(canvas, 4, 11, 20, 11);
                    line(canvas, 6, 14, 8, 14);
                    line(canvas, 16, 14, 18, 14);
                    line(canvas, 5, 17, 5, 19);
                    line(canvas, 19, 17, 19, 19);
                }
            }
            canvas.restore();
        }

        private void knob(Canvas canvas, float x, float y) {
            int color = brush.getColor();
            brush.setColor(BACKGROUND);
            brush.setStyle(Paint.Style.FILL);
            canvas.drawCircle(x, y, 2.6f, brush);
            brush.setStyle(Paint.Style.STROKE);
            brush.setColor(color);
            canvas.drawCircle(x, y, 2.6f, brush);
        }

        private void line(Canvas canvas, float... points) {
            Path path = new Path();
            path.moveTo(points[0], points[1]);
            for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
            canvas.drawPath(path, brush);
        }
    }
}
