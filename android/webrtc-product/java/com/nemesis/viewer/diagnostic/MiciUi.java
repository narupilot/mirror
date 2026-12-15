package com.nemesis.viewer.diagnostic;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.*;
import android.graphics.drawable.*;
import android.text.InputType;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

/** API 19 primitives. No outline/elevation APIs, bitmap masks or per-frame video copies. */
final class MiciUi {
    static final int INK = 0xff0d0f11, PANEL = 0xff171a1d, FIELD = 0xff262a2e,
            WHITE = 0xfff6f7f8, MUTED = 0xffb2b7bd, GREEN = 0xff51d88a,
            ACTIVE = 0xff194631, BORDER = 0xff41464b, AMBER = 0xffffbf67,
            GLASS = 0xb5090b0e;
    static final int BACK = 0, CAMERA = 1, GRID = 2, SETTINGS = 3, LOCK = 4, SIGNAL = 5;
    private final Activity owner;
    private final Typeface medium, bold;
    private final float scale;

    MiciUi(Activity owner) {
        this.owner = owner;
        android.util.DisplayMetrics m = owner.getResources().getDisplayMetrics();
        scale = Math.max(.62f, Math.min(m.widthPixels / 1280f, m.heightPixels / 720f));
        medium = Typeface.createFromAsset(owner.getAssets(), "mici/Inter-Medium.ttf");
        bold = Typeface.createFromAsset(owner.getAssets(), "mici/Inter-SemiBold.ttf");
    }

    int px(int n) { return Math.round(n * scale); }

    private int touchMin() {
        return Math.round(48 * owner.getResources().getDisplayMetrics().density);
    }

    private GradientDrawable surface(int color, int radius, int edge) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(radius));
        if (edge != 0) d.setStroke(Math.max(1, px(1)), edge);
        return d;
    }

    private Drawable control(boolean accent, boolean input) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{-android.R.attr.state_enabled}, surface(0xff373b3f, 18, 0));
        d.addState(new int[]{android.R.attr.state_pressed}, surface(0xff39825d, 18, GREEN));
        d.addState(new int[]{android.R.attr.state_focused}, surface(ACTIVE, 18, GREEN));
        d.addState(new int[]{android.R.attr.state_activated}, surface(ACTIVE, 18, 0));
        d.addState(new int[0], surface(accent ? ACTIVE : FIELD, 18, input ? BORDER : 0));
        return d;
    }

    private void type(TextView v, int size, int color, boolean heavy) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        v.setTypeface(heavy ? bold : medium);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
    }

    TextView text(String value, int size, int color, boolean heavy) {
        TextView v = new TextView(owner);
        type(v, size, color, heavy);
        v.setText(value);
        return v;
    }

    Button button(String title, boolean accent) {
        Button b = new Button(owner);
        b.setBackground(control(accent, false));
        b.setTransformationMethod(null);
        b.setText(title);
        b.setMinWidth(0);
        type(b, 22, WHITE, true);
        b.setPadding(px(16), px(10), px(16), px(10));
        b.setMinHeight(Math.max(px(64), touchMin()));
        return b;
    }

    EditText field(String hint, int inputType) {
        EditText e = new EditText(owner);
        e.setBackground(control(false, true));
        type(e, 23, WHITE, false);
        e.setHintTextColor(MUTED);
        e.setHint(hint);
        e.setContentDescription(hint);
        e.setInputType(inputType);
        e.setTypeface(medium);
        if ((inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0) e.setSingleLine(true);
        else e.setMaxLines(4);
        e.setSaveEnabled(false);
        e.setMinHeight(Math.max(px(66), touchMin()));
        e.setPadding(px(18), px(10), px(18), px(10));
        return e;
    }

    // Draw only four corner wedges and a hairline over the original TextureView.
    FrameLayout card(boolean primary) {
        FrameLayout card = new FrameLayout(owner);
        card.setBackgroundColor(INK);
        card.setForeground(new Drawable() {
            final Path corners = new Path();
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            final RectF inset = new RectF();
            final float radius = px(primary ? 32 : 24);
            @Override public boolean isStateful() { return !primary; }
            @Override protected boolean onStateChange(int[] state) {
                invalidateSelf();
                return true;
            }
            @Override protected void onBoundsChange(Rect bounds) {
                inset.set(bounds);
                corners.reset();
                corners.setFillType(Path.FillType.EVEN_ODD);
                corners.addRect(inset, Path.Direction.CW);
                corners.addRoundRect(inset, radius, radius, Path.Direction.CW);
                inset.inset(1, 1);
            }
            @Override public void draw(Canvas c) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.BLACK);
                c.drawPath(corners, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1, px(2)));
                p.setColor(primary ? 0x668795a3 : card.isPressed() || card.isFocused() ? GREEN : 0x55aab2bc);
                c.drawRoundRect(inset, radius, radius, p);
            }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
            @Override public void setAlpha(int alpha) { }
            @Override public void setColorFilter(ColorFilter filter) { }
        });
        return card;
    }

    final class Badge extends TextView {
        private final GradientDrawable dot = new GradientDrawable();
        private int tone;
        Badge(String label) { this(label, false); }
        Badge(String label, boolean compact) {
            super(owner);
            type(this, compact ? 18 : 24, WHITE, true);
            setText(label);
            if (!compact) {
                setBackground(surface(GLASS, 32, 0));
                setPadding(px(18), px(9), px(18), px(9));
            }
            setSingleLine(true);
            dot.setShape(GradientDrawable.OVAL);
            int size = px(compact ? 12 : 15);
            dot.setBounds(0, 0, size, size);
            setCompoundDrawables(dot, null, null, null);
            setCompoundDrawablePadding(px(compact ? 8 : 12));
            tone(MUTED);
        }
        void tone(int color) {
            if (tone == color) return;
            tone = color;
            dot.setColor(color);
            invalidate();
        }
    }

    void badge(FrameLayout card, Badge badge, boolean right) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | (right ? Gravity.RIGHT : Gravity.LEFT));
        int gap = px(right ? 20 : 12);
        lp.setMargins(gap, gap, gap, gap);
        card.addView(badge, lp);
    }

    private Drawable graphic(String name) {
        try (java.io.InputStream file = owner.getAssets().open("mici/" + name + ".png")) {
            return Drawable.createFromStream(file, name);
        } catch (java.io.IOException missing) {
            throw new IllegalStateException("Missing bundled MICI icon", missing);
        }
    }

    View icon(int id, String label, Runnable click) {
        View v = new View(owner) {
            final Drawable glyph = id == SETTINGS ? graphic("settings")
                    : id == LOCK ? graphic("cameras") : id == SIGNAL ? graphic("wifi_strength_full") : null;
            final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
            final RectF rect = new RectF();
            @Override protected void onDraw(Canvas c) {
                float unit = Math.min(getWidth(), getHeight()) / 84f;
                c.save();
                c.translate(getWidth() * .5f, getHeight() * .5f);
                c.scale(unit, unit);
                pen.setColor(click == null ? MUTED : WHITE);
                pen.setStyle(Paint.Style.STROKE);
                pen.setStrokeWidth(3.2f);
                pen.setStrokeCap(Paint.Cap.ROUND);
                pen.setStrokeJoin(Paint.Join.ROUND);
                if (glyph != null) {
                    glyph.setBounds(-20, -20, 20, 20);
                    glyph.draw(c);
                    c.restore();
                    return;
                }
                switch (id) {
                    case BACK:
                        c.drawLine(-16, 0, 16, 0, pen);
                        c.drawLine(-16, 0, -2, -14, pen);
                        c.drawLine(-16, 0, -2, 14, pen);
                        break;
                    case CAMERA:
                        box(c, -21, -14, 9, 14);
                        c.drawLine(9, -5, 21, -12, pen);
                        c.drawLine(21, -12, 21, 12, pen);
                        c.drawLine(21, 12, 9, 5, pen);
                        break;
                    case GRID:
                        box(c, -19, -16, 19, 16);
                        c.drawLine(4, -16, 4, 16, pen);
                        c.drawLine(4, -5, 19, -5, pen);
                        c.drawLine(4, 5, 19, 5, pen);
                        break;
                }
                c.restore();
            }
            private void box(Canvas c, int x, int y, int right, int bottom) {
                rect.set(x, y, right, bottom);
                c.drawRoundRect(rect, 4, 4, pen);
            }
        };
        if (click != null) {
            v.setContentDescription(label);
            v.setFocusable(true);
            v.setOnClickListener(ignored -> click.run());
            StateListDrawable bg = new StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_pressed}, surface(BORDER, 24, 0));
            bg.addState(new int[]{android.R.attr.state_focused}, surface(PANEL, 24, GREEN));
            bg.addState(new int[]{android.R.attr.state_activated}, surface(ACTIVE, 24, 0));
            v.setBackground(bg);
        }
        return v;
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(owner);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    void row(LinearLayout parent, View child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = px(12);
        parent.addView(child, lp);
    }

    void half(LinearLayout parent, View child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (parent.getChildCount() > 0) lp.leftMargin = px(16);
        parent.addView(child, lp);
    }

    final class Sheet extends Dialog {
        final LinearLayout body = column();
        final Button cancel = button("Cancel", false);
        final Button confirm;
        private final int maxWidth;
        private final LinearLayout shell = column();

        void notice(TextView label) {
            label.setPadding(0, 0, 0, px(10));
            shell.addView(label, shell.getChildCount() - 1, new LinearLayout.LayoutParams(-1, -2));
        }

        Sheet(String title, String action, int width) {
            super(owner, android.R.style.Theme_Holo_NoActionBar);
            maxWidth = px(width);
            Window window = getWindow();
            window.setBackgroundDrawable(new ColorDrawable(0xdc000000));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            FrameLayout root = new FrameLayout(owner);
            shell.setBackground(surface(PANEL, 32, BORDER));
            int pad = px(28);
            shell.setPadding(pad, pad, pad, pad);
            shell.setFocusableInTouchMode(true);
            TextView heading = text(title, 34, WHITE, true);
            if (action != null) {
                Drawable device = graphic("device_icon");
                device.setBounds(0, 0, px(40), px(40));
                heading.setCompoundDrawables(device, null, null, null);
                heading.setCompoundDrawablePadding(px(16));
            }
            shell.addView(heading);
            ScrollView scroll = new ScrollView(owner);
            scroll.addView(body);
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(-1, 0, 1);
            space.bottomMargin = px(12);
            shell.addView(scroll, space);
            LinearLayout actions = new LinearLayout(owner);
            cancel.setOnClickListener(v -> cancel());
            half(actions, cancel);
            confirm = action == null ? null : button(action, true);
            if (confirm != null) half(actions, confirm);
            shell.addView(actions);
            root.addView(shell, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) shell.getLayoutParams();
                int w = Math.min(maxWidth, r-l-px(32));
                int h = Math.min(px(660), b-t-px(24));
                if (w > 0 && h > 0 && (lp.width != w || lp.height != h)) {
                    lp.width = w;
                    lp.height = h;
                    shell.setLayoutParams(lp);
                }
            });
            setContentView(root);
        }
    }
}
