package dev.arcvolume.castbridge;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.arcvolume.castbridge.Diagnostics.HdmiState;
import java.io.IOException;

public final class CastArcVolume extends Activity {
    private static final String TAG = "CastArcVolume";
    private static final String DUMP = "android.permission.DUMP";
    private static final String ENABLED = "enabled";
    private static final String VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    private static final String OVERLAY = "overlay";
    private static final String UNDO_MUTE = "undo_xiaomi_mute";
    private static final String POSITION = "position";
    private static final String MAX_VOLUME = "max_volume";
    private static final int LIMIT_STEP = 5;
    private static final int[] POSITIONS = {
        Gravity.TOP | Gravity.END, Gravity.BOTTOM | Gravity.END, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
    };
    private static final int[] POSITION_LABELS = {
        R.string.top_right, R.string.bottom_right, R.string.bottom_center
    };
    private static final int GOLD = 0xffffd39b;
    private static final int INK = 0xff101c2b;
    private static volatile int serviceStatus;
    private static volatile int level = -1;
    private static volatile boolean muted;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private TextView connection;
    private Button toggle;
    private Button limit;
    private Button overlay;
    private Button position;
    private Button undoMute;
    private VolumeIndicator sample;
    private final Runnable dismiss = () -> sample.animate().alpha(0).setDuration(180).start();
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            render();
            ui.postDelayed(this, 600);
        }
    };

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(TAG, MODE_PRIVATE);
    }

    private static int placement(Context context) {
        int value = prefs(context).getInt(POSITION, 0);
        return value >= 0 && value < POSITIONS.length ? value : 0;
    }

    private static int maxVolume(Context context) {
        return Math.max(LIMIT_STEP, Math.min(prefs(context).getInt(MAX_VOLUME, 100), 100));
    }

    private static boolean overlayEnabled(Context context) {
        return prefs(context).getBoolean(OVERLAY, true);
    }

    private void render() {
        boolean permitted = hasDiagnostics(this);
        boolean enabled = isEnabled(this);
        boolean allowed = Settings.canDrawOverlays(this);
        boolean show = overlayEnabled(this);
        int status = serviceStatus;
        int volume = level;
        if (!permitted) {
            status = R.string.status_permission_required;
        } else if (!enabled) {
            status = R.string.status_disabled;
        } else if (status == 0) {
            status = R.string.status_starting;
        } else if (show && !allowed && status == R.string.status_ready) {
            status = R.string.overlay_permission;
        }
        setLabel(statusView, getString(status));
        boolean connected = enabled && permitted && volume >= 0;
        connection.setTextColor(connected ? 0xff95e6ca : 0xffbfcbdd);
        setLabel(connection, connected ? getString(muted ? R.string.link_muted : R.string.link_level, volume)
            : getString(R.string.link_idle));
        toggle.setEnabled(permitted || enabled);
        setLabel(toggle, getString(enabled ? R.string.disable_service : R.string.enable_service));
        int max = maxVolume(this);
        setLabel(limit, max < 100 ? getString(R.string.limit_on, max) : getString(R.string.limit_off));
        setLabel(overlay, getString(show ? R.string.overlay_on : R.string.overlay_off));
        setLabel(position, getString(R.string.placement, getString(POSITION_LABELS[placement(this)])));
        position.setEnabled(show);
        setLabel(undoMute, getString(prefs(this).getBoolean(UNDO_MUTE, false)
            ? R.string.undo_mute_on : R.string.undo_mute_off));
    }

    private static void setLabel(TextView view, String text) {
        if (!text.contentEquals(view.getText())) {
            view.setText(text);
        }
    }

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundResource(R.drawable.dusk);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(
            Math.min(dp(490), getResources().getDisplayMetrics().widthPixels), -1));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(54), dp(28), dp(34), dp(48));
        scroll.addView(panel, new ScrollView.LayoutParams(-1, -2));

        TextView title = label(panel, 32, Color.WHITE, 0);
        title.setTypeface(Typeface.create(Typeface.SANS_SERIF, 650, false));
        title.setText(R.string.app_name);
        android.graphics.drawable.Drawable logo = getDrawable(R.drawable.ic_arc);
        logo.setBounds(0, 0, dp(40), dp(40));
        title.setCompoundDrawablesRelative(logo, null, null, null);
        title.setCompoundDrawablePadding(dp(12));
        connection = label(panel, 15, GOLD, 15);
        connection.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        statusView = label(panel, 16, 0xffc4cedc, 7);
        statusView.setMinLines(2);
        toggle = control(panel, 14);
        toggle.setOnClickListener(view -> {
            boolean enable = !isEnabled(this);
            prefs(this).edit().putBoolean(ENABLED, enable).apply();
            if (enable) {
                startBridge(this);
            } else {
                stopService(new Intent(this, Bridge.class));
            }
            render();
        });
        limit = control(panel, 9);
        limit.setOnClickListener(view -> limit(maxVolume(this) > LIMIT_STEP ? -LIMIT_STEP : 100));
        limit.setOnKeyListener((view, code, event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                limit(code == KeyEvent.KEYCODE_DPAD_LEFT ? -LIMIT_STEP : LIMIT_STEP);
            }
            return true;
        });
        overlay = control(panel, 9);
        overlay.setOnClickListener(view -> {
            boolean show = !overlayEnabled(this);
            prefs(this).edit().putBoolean(OVERLAY, show).apply();
            if (show) {
                showSample();
            } else {
                sample.animate().cancel();
                sample.setAlpha(0f);
            }
            render();
        });
        position = control(panel, 9);
        position.setOnClickListener(view -> move(1));
        position.setOnKeyListener((view, code, event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                move(code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
            }
            return true;
        });
        undoMute = control(panel, 8);
        undoMute.setOnClickListener(view -> {
            boolean enabled = !prefs(this).getBoolean(UNDO_MUTE, false);
            prefs(this).edit().putBoolean(UNDO_MUTE, enabled).apply();
            render();
        });
        Button preview = control(panel, 8);
        preview.setText(R.string.preview);
        preview.setOnClickListener(view -> showSample());
        sample = new VolumeIndicator(this);
        sample.setAlpha(0f);
        sample.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(sample);
        setContentView(root);
        render();
        (toggle.isEnabled() ? toggle : overlay).requestFocus();
    }

    private void move(int delta) {
        int next = (placement(this) + delta + POSITIONS.length) % POSITIONS.length;
        prefs(this).edit().putInt(POSITION, next).apply();
        render();
        showSample();
    }

    private void limit(int delta) {
        int next = Math.max(LIMIT_STEP, Math.min(maxVolume(this) + delta, 100));
        prefs(this).edit().putInt(MAX_VOLUME, next).apply();
        if (isEnabled(this) && hasDiagnostics(this)) {
            startBridge(this);
        }
        render();
    }

    private void showSample() {
        int index = placement(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
            dp(VolumeIndicator.WIDTH), dp(VolumeIndicator.HEIGHT), POSITIONS[index]);
        params.setMargins(dp(32), dp(29), dp(32), dp(29));
        sample.setLayoutParams(params);
        int volume = level;
        sample.setVolume(volume < 0 ? 25 : volume, volume >= 0 && muted);
        sample.animate().cancel();
        sample.animate().alpha(1f).setDuration(100).start();
        ui.removeCallbacks(dismiss);
        ui.postDelayed(dismiss, Bridge.INDICATOR_DURATION_MS);
    }

    private TextView label(LinearLayout panel, int size, int color, int margin) {
        TextView view = new TextView(this);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        panel.addView(view, params);
        return view;
    }

    private Button control(LinearLayout panel, int margin) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setFocusable(true);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setPaddingRelative(dp(19), dp(9), dp(19), dp(9));
        button.setTextSize(17);
        button.setLetterSpacing(0);
        button.setMinHeight(dp(48));
        button.setStateListAnimator(null);
        int[][] states = {{-android.R.attr.state_enabled}, {android.R.attr.state_pressed},
            {android.R.attr.state_focused}, {}};
        int[] colors = {0x651e3045, 0xffedb473, GOLD, 0xed1b2b40};
        StateListDrawable background = new StateListDrawable();
        for (int i = 0; i < states.length; i++) {
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(colors[i]);
            shape.setCornerRadius(dp(13));
            background.addState(states[i], shape);
        }
        button.setBackgroundTintList(null);
        button.setBackground(background);
        button.setTextColor(new ColorStateList(states, new int[] {0xff8290a1, INK, INK, Color.WHITE}));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        panel.addView(button, params);
        return button;
    }

    @Override protected void onStart() {
        super.onStart();
        if (isEnabled(this) && hasDiagnostics(this)) {
            startBridge(this);
        }
        ui.post(refresh);
    }

    @Override protected void onStop() {
        ui.removeCallbacksAndMessages(null);
        sample.animate().cancel();
        sample.setAlpha(0f);
        super.onStop();
    }

    private static void startBridge(Context context) {
        try {
            context.startForegroundService(new Intent(context, Bridge.class));
        } catch (IllegalStateException | SecurityException error) {
            serviceStatus = R.string.status_start_failed;
            Log.w(TAG, "Cannot start the volume service", error);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static boolean hasDiagnostics(Context context) {
        return context.checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(ENABLED, false);
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if ((Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
                    && isEnabled(context) && hasDiagnostics(context)) {
                startBridge(context);
            }
        }
    }

    public static final class Bridge extends Service {
        private static final long INDICATOR_DURATION_MS = 1800;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final Runnable hideIndicator = this::fadeIndicator;
        private AudioManager audio;
        private WindowManager windows;
        private PowerManager power;
        private VolumeIndicator indicator;
        private HandlerThread thread;
        private Handler worker;
        private VolumeControl control;
        private volatile boolean stopping;
        private long scheduledAt = Long.MAX_VALUE;
        private int retries;
        private boolean registered;
        private final Runnable check = this::updateVolume;
        private final BroadcastReceiver volumeEvents = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action) || AudioManager.ACTION_HDMI_AUDIO_PLUG.equals(action)) {
                    retries = 4;
                    schedule(350);
                } else if (intent.getIntExtra(STREAM_TYPE, -1) == AudioManager.STREAM_MUSIC) {
                    schedule(35);
                }
            }
        };

        @Override public void onCreate() {
            super.onCreate();
            audio = getSystemService(AudioManager.class);
            windows = getSystemService(WindowManager.class);
            power = getSystemService(PowerManager.class);
            try {
                startForeground(1, notification());
            } catch (IllegalStateException | SecurityException error) {
                Log.w(TAG, "Cannot enter foreground", error);
                serviceStatus = R.string.status_start_failed;
                stopSelf();
                return;
            }
            if (!hasDiagnostics(this) || !isEnabled(this)) {
                stopSelf();
                return;
            }
            control = new VolumeControl(System.currentTimeMillis(), SystemClock.elapsedRealtime());
            thread = new HandlerThread(TAG);
            thread.start();
            worker = new Handler(thread.getLooper());
            IntentFilter events = new IntentFilter(VOLUME_CHANGED);
            events.addAction(MUTE_CHANGED);
            events.addAction(Intent.ACTION_SCREEN_ON);
            events.addAction(AudioManager.ACTION_HDMI_AUDIO_PLUG);
            registerReceiver(volumeEvents, events, null, worker, Context.RECEIVER_NOT_EXPORTED);
            registered = true;
        }

        @Override public int onStartCommand(Intent intent, int flags, int startId) {
            if (worker == null || !hasDiagnostics(this) || !isEnabled(this)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            worker.post(() -> {
                retries = 4;
                schedule(0);
            });
            return START_STICKY;
        }

        @Override public IBinder onBind(Intent intent) {
            return null;
        }

        @Override public void onDestroy() {
            stopping = true;
            main.removeCallbacksAndMessages(null);
            if (indicator != null) {
                indicator.animate().cancel();
            }
            removeIndicator();
            if (registered) {
                unregisterReceiver(volumeEvents);
            }
            if (worker != null) {
                worker.removeCallbacksAndMessages(null);
                thread.quitSafely();
                serviceStatus = 0;
            }
            level = -1;
            super.onDestroy();
        }

        private Notification notification() {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel("arc_volume",
                getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW));
            PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, CastArcVolume.class), PendingIntent.FLAG_IMMUTABLE);
            return new Notification.Builder(this, "arc_volume")
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notification_description))
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        }

        private void schedule(long delay) {
            long when = SystemClock.uptimeMillis() + delay;
            if (!stopping && when < scheduledAt) {
                worker.removeCallbacks(check);
                scheduledAt = when;
                worker.postAtTime(check, when);
            }
        }

        private void updateVolume() {
            scheduledAt = Long.MAX_VALUE;
            if (stopping || !isEnabled(this)) {
                return;
            }
            try {
                Diagnostics.AudioState state = Diagnostics.readAudio();
                HdmiState hdmi = state.arc ? Diagnostics.readHdmi() : new HdmiState();
                if (stopping || !isEnabled(this)) {
                    return;
                }
                state.undoQuickMute = prefs(this).getBoolean(UNDO_MUTE, false)
                    && level >= 0 && !muted && power.isInteractive();
                control.maxVolume = maxVolume(this);
                VolumeControl.Action action = control.update(state, hdmi,
                    System.currentTimeMillis(), SystemClock.elapsedRealtime());
                int current = hdmi.active ? hdmi.volume : -1;
                if (current >= 0 && level >= 0 && (current != level || muted != hdmi.muted)) {
                    main.post(() -> showIndicator(hdmi));
                }
                publish(current, hdmi.muted, control.status);
                if (action != VolumeControl.Action.NONE && !stopping && isEnabled(this)) {
                    if (action == VolumeControl.Action.UNDO_QUICK_MUTE) {
                        if (audio.isStreamMute(AudioManager.STREAM_MUSIC)
                                && prefs(this).getBoolean(UNDO_MUTE, false)) {
                            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
                        }
                    } else {
                        int direction = action == VolumeControl.Action.RAISE ? AudioManager.ADJUST_RAISE
                            : action == VolumeControl.Action.LOWER ? AudioManager.ADJUST_LOWER
                            : AudioManager.ADJUST_TOGGLE_MUTE;
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
                    }
                }
                if (control.delay >= 0) {
                    schedule(control.delay);
                } else if (current < 0) {
                    retryConnection();
                }
            } catch (IOException | RuntimeException error) {
                int failure = error instanceof IOException ? R.string.status_diagnostics_unavailable
                    : R.string.status_request_failed;
                control.reset(System.currentTimeMillis(), SystemClock.elapsedRealtime(), failure);
                publish(-1, false, failure);
                Log.w(TAG, "Volume check failed", error);
                retryConnection();
            }
        }

        private void publish(int current, boolean silent, int status) {
            if (!stopping) {
                muted = silent;
                level = current;
                serviceStatus = status;
            }
        }

        private void retryConnection() {
            if (retries > 0) {
                retries--;
                schedule(1500);
            }
        }

        private void showIndicator(HdmiState hdmi) {
            if (stopping || !overlayEnabled(this) || !power.isInteractive() || !Settings.canDrawOverlays(this)) {
                return;
            }
            if (indicator == null) {
                indicator = new VolumeIndicator(this);
            }
            indicator.animate().cancel();
            indicator.setVolume(hdmi.volume, hdmi.muted);
            if (!indicator.isAttachedToWindow()) {
                WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    pixels(VolumeIndicator.WIDTH), pixels(VolumeIndicator.HEIGHT),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
                params.setTitle("Cast ARC Volume — HDMI");
                int index = placement(this);
                params.gravity = POSITIONS[index];
                params.x = index == 2 ? 0 : pixels(32);
                params.y = pixels(29);
                indicator.setAlpha(0f);
                try {
                    windows.addView(indicator, params);
                } catch (WindowManager.BadTokenException | SecurityException exception) {
                    Log.w(TAG, "Could not show HDMI volume indicator");
                    return;
                }
            }
            if (indicator.getAlpha() < 1f) {
                indicator.animate().alpha(1f).setDuration(120).start();
            }
            main.removeCallbacks(hideIndicator);
            main.postDelayed(hideIndicator, INDICATOR_DURATION_MS);
        }

        private void fadeIndicator() {
            if (indicator != null && indicator.isAttachedToWindow()) {
                indicator.animate().alpha(0f).setDuration(200)
                    .withEndAction(this::removeIndicator).start();
            }
        }

        private void removeIndicator() {
            if (indicator != null && indicator.isAttachedToWindow()) {
                windows.removeViewImmediate(indicator);
            }
        }

        private int pixels(int dp) {
            return Math.round(dp * getResources().getDisplayMetrics().density);
        }
    }

    private static final class VolumeIndicator extends View {
        private static final int WIDTH = 276;
        private static final int HEIGHT = 54;
        private static final int FOREGROUND = 0xfff9fbff;
        private static final int SURFACE = 0xf0101c2b;
        private static final int TRACK = 0xff343d4b;
        private static final int ACCENT = GOLD;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint speakerStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint digits = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path speaker = new Path();
        private final float baseline;
        private int level;
        private boolean muted;
        private String value = "0";

        VolumeIndicator(Context context) {
            super(context);
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeWidth(1);
            outline.setShader(new LinearGradient(0, 0, 0, HEIGHT,
                0x88c7d8eb, 0x5192a2b6, Shader.TileMode.CLAMP));

            speakerStroke.setColor(FOREGROUND);
            speakerStroke.setStyle(Paint.Style.STROKE);
            speakerStroke.setStrokeWidth(1.9f);
            speakerStroke.setStrokeJoin(Paint.Join.ROUND);
            speakerStroke.setStrokeCap(Paint.Cap.ROUND);
            speaker.moveTo(18, 23);
            speaker.lineTo(23, 23);
            speaker.lineTo(30, 17);
            speaker.lineTo(30, 37);
            speaker.lineTo(23, 31);
            speaker.lineTo(18, 31);
            speaker.close();

            digits.setTextSize(28);
            digits.setTextAlign(Paint.Align.RIGHT);
            digits.setTypeface(Typeface.create(Typeface.SANS_SERIF, 650, false));
            digits.setFontFeatureSettings("'tnum' 1");
            baseline = HEIGHT / 2f - (digits.ascent() + digits.descent()) / 2f;
        }

        void setVolume(int level, boolean muted) {
            this.level = level;
            this.muted = muted;
            value = Integer.toString(level);
            setContentDescription(muted ? getContext().getString(R.string.status_muted)
                : getContext().getString(R.string.soundbar_volume, level));
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int save = canvas.save();
            canvas.scale(getWidth() / (float) WIDTH, getHeight() / (float) HEIGHT);

            fill.setColor(SURFACE);
            canvas.drawRoundRect(1, 1, WIDTH - 1, HEIGHT - 1, 18, 18, fill);
            canvas.drawRoundRect(1, 1, WIDTH - 1, HEIGHT - 1, 18, 18, outline);

            speakerStroke.setColor(muted ? 0xffffa598 : ACCENT);
            canvas.drawPath(speaker, speakerStroke);
            if (muted) {
                canvas.drawLine(35, 23, 43, 31, speakerStroke);
                canvas.drawLine(43, 23, 35, 31, speakerStroke);
            } else {
                canvas.drawArc(17, 17, 37, 37, -43, 86, false, speakerStroke);
                canvas.drawArc(12, 12, 42, 42, -40, 80, false, speakerStroke);
            }

            float trackLeft = 54;
            float trackRight = 200;
            fill.setColor(TRACK);
            canvas.drawRoundRect(trackLeft, 23, trackRight, 31, 4, 4, fill);
            if (!muted && level > 0) {
                float filledRight = trackLeft + (trackRight - trackLeft) * level / 100f;
                fill.setColor(ACCENT);
                canvas.drawRoundRect(trackLeft, 23, filledRight, 31, 4, 4, fill);
                canvas.drawCircle(Math.max(trackLeft + 3, filledRight - 2), 27, 5, fill);
            }

            digits.setColor(muted ? 0xffffa598 : FOREGROUND);
            canvas.drawText(value, WIDTH - 16, baseline, digits);
            canvas.restoreToCount(save);
        }
    }
}
