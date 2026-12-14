package com.muse.questvoice;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * Rotating voice-selector dial (v0.5.0 UI redesign).
 *
 * A neon ring with one detent per effect (16). Drag around the ring to
 * spin it — clockwise advances to the next voice, like a tuner — with a
 * haptic tick and a live callback at every detent, so the effect changes
 * while you spin, not just on release. On release it snaps to the
 * nearest detent with a short animation. Tapping a label on the ring
 * jumps straight to that voice; tapping the center hub fires
 * onCenterTap() (MainActivity uses it to toggle Clean <-> last voice).
 * The selected voice name is drawn big in the hub; a magenta pointer at
 * 12 o'clock marks the active detent.
 *
 * Labels are laid out counterclockwise in index order so that a
 * clockwise drag brings the *next* voice to the pointer — the way a
 * physical rotary selector with a fixed pointer behaves.
 *
 * Pure Canvas, no assets. Sized square by onMeasure (capped ~360dp).
 */
public class VoiceDialView extends View {

    public interface Listener {
        /** Fired at every detent while spinning, and on tap-select. */
        void onVoiceSelected(int index);
        /** Center hub tapped (no drag). */
        void onCenterTap();
    }

    private final String[] labels;
    private final Listener listener;
    private final float stepDeg;

    private int selected;
    /** Current dial rotation in degrees; selected == round(rotation/step). */
    private float rotation;
    private ValueAnimator snapAnim;

    // Touch tracking
    private float lastTouchAngle;
    private float downX, downY;
    private long downTime;
    private boolean dragging;
    private boolean downInHub;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path pointerPath = new Path();

    public VoiceDialView(Context context, String[] labels, Listener listener) {
        super(context);
        this.labels = labels;
        this.listener = listener;
        this.stepDeg = 360f / labels.length;
        setContentDescription("Voice selector dial. Drag to rotate, "
                + "tap center for clean voice.");
    }

    public int getSelected() { return selected; }

    /** Programmatic select (no callback), animated unless instant. */
    public void setSelected(int index, boolean animate) {
        int n = labels.length;
        index = ((index % n) + n) % n;
        selected = index;
        float target = nearestRotationFor(index);
        if (animate) {
            animateRotationTo(target);
        } else {
            cancelSnap();
            rotation = target;
            invalidate();
        }
    }

    /** Step one detent (prev/next arrow buttons). Fires the callback. */
    public void stepBy(int delta) {
        int n = labels.length;
        int next = ((selected + delta) % n + n) % n;
        selected = next;
        animateRotationTo(nearestRotationFor(next));
        tick();
        if (listener != null) listener.onVoiceSelected(next);
    }

    /** Rotation value closest to current that puts index at the pointer. */
    private float nearestRotationFor(int index) {
        float base = index * stepDeg;
        float turns = Math.round((rotation - base) / 360f);
        return base + turns * 360f;
    }

    private void animateRotationTo(float target) {
        cancelSnap();
        if (Math.abs(target - rotation) < 0.01f) {
            rotation = target;
            invalidate();
            return;
        }
        snapAnim = ValueAnimator.ofFloat(rotation, target);
        snapAnim.setDuration(220);
        snapAnim.setInterpolator(new DecelerateInterpolator());
        snapAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                rotation = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        snapAnim.start();
    }

    private void cancelSnap() {
        if (snapAnim != null) {
            snapAnim.cancel();
            snapAnim = null;
        }
    }

    private void tick() {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    // ------------------------------------------------------------ measure

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int maxPx = CyberUi.dp(getContext(), 360);
        int w = MeasureSpec.getSize(widthSpec);
        int size = Math.min(w > 0 ? w : maxPx, maxPx);
        setMeasuredDimension(size, size);
    }

    // -------------------------------------------------------------- touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = Math.min(cx, cy);
        float x = e.getX(), y = e.getY();
        float dist = (float) Math.hypot(x - cx, y - cy);
        float angle = (float) Math.toDegrees(Math.atan2(y - cy, x - cx));

        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancelSnap();
                downX = x; downY = y;
                downTime = e.getEventTime();
                lastTouchAngle = angle;
                dragging = false;
                downInHub = dist < r * 0.42f;
                return true;

            case MotionEvent.ACTION_MOVE: {
                float moved = (float) Math.hypot(x - downX, y - downY);
                if (!dragging && moved > CyberUi.dp(getContext(), 10)
                        && !downInHub) {
                    dragging = true;
                }
                if (dragging) {
                    float delta = angle - lastTouchAngle;
                    // Unwrap across the +/-180 seam.
                    if (delta > 180f) delta -= 360f;
                    if (delta < -180f) delta += 360f;
                    // Clockwise finger motion (angle increasing in screen
                    // coords) advances to the next voice.
                    rotation += delta;
                    lastTouchAngle = angle;
                    int n = labels.length;
                    int idx = ((Math.round(rotation / stepDeg) % n) + n) % n;
                    if (idx != selected) {
                        selected = idx;
                        tick();
                        if (listener != null) listener.onVoiceSelected(idx);
                    }
                    invalidate();
                }
                return true;
            }

            case MotionEvent.ACTION_UP: {
                long dt = e.getEventTime() - downTime;
                float moved = (float) Math.hypot(x - downX, y - downY);
                if (!dragging && moved < CyberUi.dp(getContext(), 14)
                        && dt < 400) {
                    if (downInHub) {
                        tick();
                        if (listener != null) listener.onCenterTap();
                    } else if (dist > r * 0.42f) {
                        // Tap on the ring: jump to the nearest detent.
                        // Label i sits at angle -90 - i*step + rotation,
                        // so solve for i from the tapped angle.
                        float rel = (-90f + rotation - angle) / stepDeg;
                        int n = labels.length;
                        int idx = ((Math.round(rel) % n) + n) % n;
                        if (idx != selected) {
                            selected = idx;
                            tick();
                            if (listener != null) listener.onVoiceSelected(idx);
                        }
                        animateRotationTo(nearestRotationFor(selected));
                    }
                } else {
                    // Snap to nearest detent after a spin.
                    animateRotationTo(nearestRotationFor(selected));
                }
                dragging = false;
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                animateRotationTo(nearestRotationFor(selected));
                return true;
        }
        return super.onTouchEvent(e);
    }

    // --------------------------------------------------------------- draw

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float r = Math.min(cx, cy) - CyberUi.dp(getContext(), 6);
        float ringR = r * 0.86f;          // detent/label ring radius
        float hubR = r * 0.42f;

        // Outer glow rings (layered translucent strokes).
        paint.setStyle(Paint.Style.STROKE);
        for (int i = 3; i >= 1; i--) {
            paint.setColor(CyberUi.alpha(CyberUi.CYAN, 26 * i));
            paint.setStrokeWidth(CyberUi.dp(getContext(), 2 + i * 3));
            canvas.drawCircle(cx, cy, r * 0.97f, paint);
        }
        paint.setColor(CyberUi.CYAN);
        paint.setStrokeWidth(CyberUi.dp(getContext(), 2.5f));
        canvas.drawCircle(cx, cy, r * 0.97f, paint);
        paint.setColor(CyberUi.alpha(CyberUi.MAGENTA, 0xAA));
        paint.setStrokeWidth(CyberUi.dp(getContext(), 1.5f));
        canvas.drawCircle(cx, cy, r * 0.70f, paint);

        // Progress arc from top to the selected detent position.
        paint.setColor(CyberUi.alpha(CyberUi.MAGENTA, 0xCC));
        paint.setStrokeWidth(CyberUi.dp(getContext(), 4));
        paint.setStrokeCap(Paint.Cap.ROUND);
        RectF arcBox = new RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
        float sweep = -selected * stepDeg;
        if (sweep != 0f) canvas.drawArc(arcBox, -90f, sweep, false, paint);
        paint.setStrokeCap(Paint.Cap.BUTT);

        // Detent ticks + labels.
        paint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < labels.length; i++) {
            double a = Math.toRadians(-90f - i * stepDeg + rotation);
            float cos = (float) Math.cos(a);
            float sin = (float) Math.sin(a);
            boolean sel = i == selected;

            // Tick
            float t0 = r * 0.925f, t1 = r * (sel ? 0.845f : 0.885f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(sel ? CyberUi.MAGENTA
                    : CyberUi.alpha(CyberUi.CYAN, 0x77));
            paint.setStrokeWidth(CyberUi.dp(getContext(), sel ? 3.5f : 2f));
            canvas.drawLine(cx + cos * t0, cy + sin * t0,
                    cx + cos * t1, cy + sin * t1, paint);

            // Label (upright, on the ring)
            float lx = cx + cos * ringR * 0.90f;
            float ly = cy + sin * ringR * 0.90f;
            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(sel ? Typeface.create(Typeface.MONOSPACE,
                    Typeface.BOLD) : Typeface.MONOSPACE);
            paint.setTextSize(CyberUi.dp(getContext(), sel ? 13.5f : 11f));
            if (sel) {
                // Glow pass behind the selected label.
                paint.setColor(CyberUi.alpha(CyberUi.MAGENTA, 0x66));
                canvas.drawText(labels[i], lx, ly + paint.getTextSize() * 0.36f
                        + CyberUi.dp(getContext(), 1.5f), paint);
                paint.setColor(Color.WHITE);
            } else {
                paint.setColor(CyberUi.DIM);
            }
            canvas.drawText(labels[i], lx,
                    ly + paint.getTextSize() * 0.36f, paint);
        }

        // Pointer triangle at 12 o'clock.
        float pw = CyberUi.dp(getContext(), 11);
        float pTop = cy - r * 1.0f;
        float pBot = cy - r * 0.90f;
        pointerPath.reset();
        pointerPath.moveTo(cx - pw, pTop);
        pointerPath.lineTo(cx + pw, pTop);
        pointerPath.lineTo(cx, pBot);
        pointerPath.close();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(CyberUi.MAGENTA);
        canvas.drawPath(pointerPath, paint);

        // Hub.
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(CyberUi.PANEL);
        canvas.drawCircle(cx, cy, hubR, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(CyberUi.CYAN);
        paint.setStrokeWidth(CyberUi.dp(getContext(), 2.5f));
        canvas.drawCircle(cx, cy, hubR, paint);
        paint.setColor(CyberUi.alpha(CyberUi.MAGENTA, 0x88));
        paint.setStrokeWidth(CyberUi.dp(getContext(), 1.5f));
        canvas.drawCircle(cx, cy, hubR * 0.92f, paint);

        // Hub text: VOICE / name / position / hint.
        paint.setStyle(Paint.Style.FILL);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(CyberUi.dp(getContext(), 11));
        paint.setColor(CyberUi.MAGENTA);
        canvas.drawText("// VOICE //", cx, cy - hubR * 0.52f, paint);

        String name = labels[selected].toUpperCase();
        paint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        float nameSize = CyberUi.dp(getContext(),
                name.length() > 8 ? 21 : 26);
        paint.setTextSize(nameSize);
        // Shrink to fit hub width if needed.
        float maxW = hubR * 1.78f;
        float w = paint.measureText(name);
        if (w > maxW) paint.setTextSize(nameSize * maxW / w);
        paint.setColor(CyberUi.alpha(CyberUi.CYAN, 0x55));
        canvas.drawText(name, cx, cy + nameSize * 0.38f
                + CyberUi.dp(getContext(), 2), paint);
        paint.setColor(Color.WHITE);
        canvas.drawText(name, cx, cy + nameSize * 0.38f, paint);

        paint.setTypeface(Typeface.MONOSPACE);
        paint.setTextSize(CyberUi.dp(getContext(), 11));
        paint.setColor(CyberUi.DIM);
        canvas.drawText(String.format("%02d / %02d",
                selected + 1, labels.length), cx, cy + hubR * 0.55f, paint);
        paint.setTextSize(CyberUi.dp(getContext(), 9.5f));
        paint.setColor(CyberUi.FAINT);
        canvas.drawText(selected == 0 ? "TAP: RESTORE" : "TAP: CLEAN",
                cx, cy + hubR * 0.78f, paint);
    }
}
