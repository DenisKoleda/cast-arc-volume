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
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.graphics.Typeface;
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
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CastArcVolume extends Activity {
    private static final String TAG = "CastArcVolume";
    private static final String DUMP = "android.permission.DUMP";
    private static final String ENABLED = "enabled";
    private static final String VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    private static final String STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    private static volatile String serviceStatus;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private Button toggle;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            boolean permitted = hasDiagnostics(CastArcVolume.this);
            boolean enabled = isEnabled(CastArcVolume.this);
            if (!permitted) {
                statusView.setText(getString(R.string.status_permission_required));
            } else if (!enabled) {
                statusView.setText(getString(R.string.status_disabled));
            } else if (serviceStatus == null) {
                statusView.setText(getString(R.string.status_starting));
            } else {
                statusView.setText(serviceStatus);
            }
            toggle.setEnabled(permitted);
            toggle.setText(enabled ? getString(R.string.disable_service) : getString(R.string.enable_service));
            ui.postDelayed(this, 600);
        }
    };

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(48), dp(28), dp(48), dp(28));
        panel.setBackgroundColor(Color.rgb(16, 21, 30));

        TextView title = new TextView(this);
        title.setText(getString(R.string.app_name));
        title.setTextColor(Color.WHITE);
        title.setTextSize(32);
        panel.addView(title);

        statusView = new TextView(this);
        statusView.setTextColor(Color.rgb(190, 205, 220));
        statusView.setTextSize(17);
        statusView.setPadding(0, dp(14), 0, dp(24));
        panel.addView(statusView);

        toggle = new Button(this);
        toggle.setAllCaps(false);
        toggle.setOnClickListener(view -> {
            boolean enable = !isEnabled(this);
            getSharedPreferences(TAG, MODE_PRIVATE).edit().putBoolean(ENABLED, enable).apply();
            if (enable) {
                startForegroundService(new Intent(this, Bridge.class));
            } else {
                stopService(new Intent(this, Bridge.class));
            }
            ui.removeCallbacks(refresh);
            ui.post(refresh);
        });
        panel.addView(toggle, new LinearLayout.LayoutParams(dp(188), dp(54)));
        setContentView(panel);
        toggle.requestFocus();
    }

    @Override protected void onStart() {
        super.onStart();
        if (isEnabled(this) && hasDiagnostics(this)) {
            startForegroundService(new Intent(this, Bridge.class));
        }
        ui.post(refresh);
    }

    @Override protected void onStop() {
        ui.removeCallbacks(refresh);
        super.onStop();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static boolean hasDiagnostics(Context context) {
        return context.checkSelfPermission(DUMP) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isEnabled(Context context) {
        return context.getSharedPreferences(TAG, MODE_PRIVATE).getBoolean(ENABLED, false);
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (isEnabled(context) && hasDiagnostics(context)) {
                context.startForegroundService(new Intent(context, Bridge.class));
            }
        }
    }

    public static final class Bridge extends Service {
        private static final long REQUEST_MAX_AGE_MS = 3000;
        private static final long REPORT_TIMEOUT_MS = 1500;
        private static final long FOLLOW_TIMEOUT_MS = 45_000;
        private static final long REPORT_CHECK_MS = 60;
        private static final long MIN_STEP_INTERVAL_MS = 155;
        private static final long MUTE_SETTLE_MS = 525;
        private static final int MAX_PENDING_STEPS = 2;
        private static final long INDICATOR_DURATION_MS = 1800;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final Runnable hideIndicator = this::fadeIndicator;
        private AudioManager audio;
        private WindowManager windows;
        private PowerManager power;
        private VolumeIndicator indicator;
        private int lastHdmiVolume = -1;
        private boolean lastHdmiMute;
        private HandlerThread thread;
        private Handler worker;
        private long lastRequestMillis;
        private long lastMuteMillis;
        private int target = -1;
        private long followUntil;
        private long stepDeadline;
        private long nextStep;
        private Boolean desiredMute;
        private long muteCheckAt;
        private long muteDeadline;
        private boolean muteCorrectionSent;
        private int confirmedVolume;
        private int pendingSteps;
        private int stepDirection;
        private volatile boolean stopping;
        private final Runnable check = this::updateVolume;
        private final BroadcastReceiver volumeEvents = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent.getIntExtra(STREAM_TYPE, -1) == AudioManager.STREAM_MUSIC) {
                    schedule(35);
                }
            }
        };

        @Override public void onCreate() {
            super.onCreate();
            audio = getSystemService(AudioManager.class);
            windows = getSystemService(WindowManager.class);
            power = getSystemService(PowerManager.class);
            startForeground(1, notification());
            if (!hasDiagnostics(this) || !isEnabled(this)) {
                stopSelf();
                return;
            }
            lastRequestMillis = System.currentTimeMillis();
            lastMuteMillis = lastRequestMillis;
            thread = new HandlerThread(TAG);
            thread.start();
            worker = new Handler(thread.getLooper());
            IntentFilter events = new IntentFilter(VOLUME_CHANGED);
            events.addAction(MUTE_CHANGED);
            registerReceiver(volumeEvents, events, null,
                worker, Context.RECEIVER_NOT_EXPORTED);
            worker.post(this::checkDiagnostics);
        }

        @Override public int onStartCommand(Intent intent, int flags, int startId) {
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
            if (worker != null) {
                unregisterReceiver(volumeEvents);
                worker.removeCallbacksAndMessages(null);
                thread.quitSafely();
            }
            serviceStatus = null;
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

        private void checkDiagnostics() {
            try {
                AudioState audioState = readAudio();
                HdmiState hdmiState = readHdmi();
                if (audioState.arc && hdmiState.active && hdmiState.volume >= 0) {
                    lastHdmiVolume = hdmiState.volume;
                    lastHdmiMute = hdmiState.muted;
                    showStatus(getString(R.string.status_ready),
                        "Ready on HDMI ARC at " + hdmiState.volume);
                } else {
                    showStatus(getString(R.string.status_waiting_arc), "Waiting for HDMI ARC audio");
                }
            } catch (IOException exception) {
                stopFollowing(getString(R.string.status_diagnostics_unavailable), exception.getMessage());
            }
        }

        private void schedule(long delay) {
            if (!stopping && !worker.hasCallbacks(check)) {
                worker.postDelayed(check, delay);
            }
        }

        private void updateVolume() {
            if (stopping) {
                return;
            }
            try {
                AudioState audioState = readAudio();
                long now = SystemClock.elapsedRealtime();
                updateMuteRequest(audioState, now);
                if (audioState.requestMillis > lastRequestMillis) {
                    lastRequestMillis = audioState.requestMillis;
                    if (isFresh(audioState.requestMillis) && audioState.arc) {
                        target = audioState.requestedVolume;
                        followUntil = now + FOLLOW_TIMEOUT_MS;
                        Log.i(TAG, "Cast requested " + target);
                    }
                }
                if (!audioState.arc) {
                    lastHdmiVolume = -1;
                    if (target < 0 && desiredMute == null) {
                        return;
                    }
                    desiredMute = null;
                    stopFollowing(getString(R.string.status_waiting_cast), "ARC inactive or request expired");
                    return;
                }
                HdmiState hdmiState = readHdmi();
                observeHdmi(hdmiState, target < 0 && desiredMute == null);
                if (desiredMute != null && !followMute(now, hdmiState)) {
                    return;
                }
                if (target >= 0) {
                    if (now >= followUntil) {
                        stopFollowing(getString(R.string.status_waiting_cast), "Volume request expired");
                    } else {
                        followVolume(now, hdmiState);
                    }
                }
            } catch (IOException | RuntimeException exception) {
                desiredMute = null;
                stopFollowing(getString(R.string.status_request_failed), exception.getMessage());
            }
        }

        private void observeHdmi(HdmiState hdmi, boolean external) {
            if (!hdmi.active || hdmi.volume < 0) {
                lastHdmiVolume = -1;
                return;
            }
            boolean changed = lastHdmiVolume >= 0
                && (hdmi.volume != lastHdmiVolume || hdmi.muted != lastHdmiMute);
            lastHdmiVolume = hdmi.volume;
            lastHdmiMute = hdmi.muted;
            if (external && changed) {
                main.post(() -> showIndicator(hdmi));
            }
        }

        private void showIndicator(HdmiState hdmi) {
            if (stopping || !power.isInteractive() || !Settings.canDrawOverlays(this)) {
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
                params.gravity = Gravity.TOP | Gravity.END;
                params.x = pixels(24);
                params.y = pixels(26);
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
            Log.i(TAG, hdmi.muted ? "Showing HDMI mute" : "Showing HDMI volume " + hdmi.volume);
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

        private void updateMuteRequest(AudioState state, long now) {
            long commandMillis = Math.max(state.muteMillis, state.unmuteMillis);
            if (commandMillis <= lastMuteMillis || !isFresh(commandMillis)) {
                return;
            }
            lastMuteMillis = commandMillis;
            desiredMute = commandMillis == state.muteMillis;
            long age = System.currentTimeMillis() - commandMillis;
            muteCheckAt = now + Math.max(0, MUTE_SETTLE_MS - age);
            muteDeadline = muteCheckAt + REPORT_TIMEOUT_MS;
            muteCorrectionSent = false;
            if (desiredMute) {
                if (state.requestMillis <= commandMillis) {
                    lastRequestMillis = Math.max(lastRequestMillis, state.requestMillis);
                }
                stopFollowing(getString(R.string.status_checking_mute), "Cast requested mute");
            }
        }

        private boolean followMute(long now, HdmiState hdmi) {
            if (now < muteCheckAt) {
                schedule(REPORT_CHECK_MS);
                return false;
            }
            if (!hdmi.active || hdmi.volume < 0 || now >= muteDeadline || stopping) {
                desiredMute = null;
                stopFollowing(getString(R.string.status_mute_unconfirmed), "HDMI mute status unavailable");
                return false;
            }
            if (hdmi.muted == desiredMute) {
                desiredMute = null;
                showStatus(hdmi.muted ? getString(R.string.status_muted) : getString(R.string.status_unmuted),
                    hdmi.muted ? "Confirmed HDMI mute" : "Confirmed HDMI unmute");
                return true;
            }
            if (!muteCorrectionSent) {
                // Xiaomi sends the same CEC toggle for mute and unmute.
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0);
                muteCorrectionSent = true;
                Log.i(TAG, "Correcting HDMI mute to " + desiredMute);
            }
            schedule(REPORT_CHECK_MS);
            return false;
        }

        private void followVolume(long now, HdmiState hdmi) {
            if (!hdmi.active || hdmi.volume < 0) {
                stopFollowing(getString(R.string.status_soundbar_unavailable), "No usable HDMI audio status");
                return;
            }
            if (hdmi.muted) {
                stopFollowing(getString(R.string.status_muted), "Soundbar is muted");
                return;
            }
            if (pendingSteps > 0) {
                int movement = (hdmi.volume - confirmedVolume) * stepDirection;
                if (movement < 0 || movement > pendingSteps) {
                    stopFollowing(getString(R.string.status_remote_override), "HDMI volume moved outside pending steps");
                    return;
                }
                pendingSteps -= movement;
                if (pendingSteps > 0 && now >= stepDeadline) {
                    stopFollowing(getString(R.string.status_step_unconfirmed), "Pending HDMI steps timed out");
                    return;
                }
            }
            confirmedVolume = hdmi.volume;
            if (pendingSteps == 0 && confirmedVolume == target) {
                stopFollowing(getString(R.string.soundbar_volume, hdmi.volume), "Reached HDMI volume " + hdmi.volume);
                return;
            }
            int projectedVolume = confirmedVolume + pendingSteps * stepDirection;
            int direction = Integer.compare(target, projectedVolume);
            if (pendingSteps >= MAX_PENDING_STEPS || (pendingSteps > 0 && direction != stepDirection)) {
                schedule(REPORT_CHECK_MS);
                return;
            }
            if (now < nextStep) {
                schedule(nextStep - now);
                return;
            }
            if (stopping) {
                return;
            }
            pendingSteps++;
            stepDirection = direction;
            stepDeadline = now + REPORT_TIMEOUT_MS;
            nextStep = now + MIN_STEP_INTERVAL_MS;
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, stepDirection > 0
                ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
            schedule(REPORT_CHECK_MS);
        }

        private void stopFollowing(String status, String detail) {
            target = -1;
            pendingSteps = 0;
            showStatus(status, detail);
        }

        private void showStatus(String status, String detail) {
            if (!stopping) {
                serviceStatus = status;
                Log.i(TAG, detail);
            }
        }
    }

    private static final class VolumeIndicator extends View {
        private static final int WIDTH = 266;
        private static final int HEIGHT = 54;
        private static final int FOREGROUND = 0xfff9fbff;
        private static final int SURFACE = 0xed141b25;
        private static final int TRACK = 0xff343d4b;
        private static final int ACCENT = 0xffe6bd8b;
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
            speakerStroke.setStrokeWidth(1.4f);
            speakerStroke.setStrokeJoin(Paint.Join.ROUND);
            speakerStroke.setStrokeCap(Paint.Cap.ROUND);
            speaker.moveTo(18, 23);
            speaker.lineTo(23, 23);
            speaker.lineTo(30, 17);
            speaker.lineTo(30, 37);
            speaker.lineTo(23, 31);
            speaker.lineTo(18, 31);
            speaker.close();

            digits.setTextSize(27);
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
            canvas.drawRoundRect(1, 1, WIDTH - 1, HEIGHT - 1, 13, 13, fill);
            canvas.drawRoundRect(1, 1, WIDTH - 1, HEIGHT - 1, 13, 13, outline);

            canvas.drawPath(speaker, speakerStroke);
            if (muted) {
                canvas.drawLine(17, 17, 38, 37, speakerStroke);
            } else {
                canvas.drawArc(17, 17, 37, 37, -43, 86, false, speakerStroke);
                canvas.drawArc(12, 12, 42, 42, -40, 80, false, speakerStroke);
            }

            float trackLeft = 54;
            float trackRight = 202;
            fill.setColor(TRACK);
            canvas.drawRoundRect(trackLeft, 23, trackRight, 31, 4, 4, fill);
            if (!muted && level > 0) {
                float filledRight = trackLeft + (trackRight - trackLeft) * level / 100f;
                fill.setColor(ACCENT);
                canvas.drawRoundRect(trackLeft, 23, filledRight, 31, 4, 4, fill);
            }

            digits.setColor(muted ? 0xffb9c3d2 : FOREGROUND);
            canvas.drawText(value, WIDTH - 16, baseline, digits);
            canvas.restoreToCount(save);
        }
    }

    private static final Pattern CAST_REQUEST = Pattern.compile(
        "^\\s*(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}:\\d{3}) "
            + "setStreamVolume\\(stream:STREAM_MUSIC index:(\\d{1,3}) flags:0x[0-9a-fA-F]+\\)"
            + " from com\\.google\\.android\\.apps\\.mediashell\\s*$");
    private static final Pattern CAST_MUTE = Pattern.compile(
        "^\\s*(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}:\\d{3}) "
            + "adjustStreamVolume\\(stream:STREAM_MUSIC dir:ADJUST_(MUTE|UNMUTE) flags:0x[0-9a-fA-F]+\\)"
            + " from com\\.google\\.android\\.apps\\.mediashell\\s*$");
    private static final Pattern HDMI_REPORT = Pattern.compile(
        "^\\s*\\[R\\] time=.*? message=<Report Audio Status> 50:7A:([0-9A-Fa-f]{2})\\s*$");
    private static final DateTimeFormatter AUDIO_TIME =
        DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss:SSS", Locale.ROOT);

    private static final class AudioState {
        boolean arc;
        long requestMillis;
        int requestedVolume;
        long muteMillis;
        long unmuteMillis;
    }

    private static final class HdmiState {
        boolean active;
        boolean muted;
        int volume = -1;
    }

    private static AudioState readAudio() throws IOException {
        AudioState state = new AudioState();
        ZoneId zone = ZoneId.systemDefault();
        ZonedDateTime wallTime = ZonedDateTime.now(zone);
        boolean music = false;
        boolean sawMusic = false;
        Process process = openDump("audio");
        try (BufferedReader lines = reader(process)) {
            String line;
            while ((line = lines.readLine()) != null) {
                String field = line.trim();
                if (field.startsWith("- STREAM_")) {
                    music = field.equals("- STREAM_MUSIC:");
                    sawMusic |= music;
                }
                if (music && field.startsWith("Devices:")) {
                    state.arc = field.contains("hdmi_arc") || field.contains("hdmi_earc");
                    music = false;
                }
                Matcher match = CAST_REQUEST.matcher(line);
                if (match.matches()) {
                    long millis = eventTime(match.group(1), wallTime);
                    int volume = Integer.parseInt(match.group(2));
                    if (volume <= 100 && millis >= state.requestMillis) {
                        state.requestMillis = millis;
                        state.requestedVolume = volume;
                    }
                }
                Matcher mute = CAST_MUTE.matcher(line);
                if (mute.matches()) {
                    long millis = eventTime(mute.group(1), wallTime);
                    if (mute.group(2).equals("MUTE")) {
                        state.muteMillis = Math.max(state.muteMillis, millis);
                    } else {
                        state.unmuteMillis = Math.max(state.unmuteMillis, millis);
                    }
                }
            }
        } finally {
            process.destroy();
        }
        if (!sawMusic) {
            throw new IOException("AudioService dump unavailable for this application");
        }
        return state;
    }

    private static HdmiState readHdmi() throws IOException {
        HdmiState state = new HdmiState();
        boolean sawSystemAudio = false;
        boolean arc = false;
        boolean earc = false;
        Process process = openDump("hdmi_control");
        try (BufferedReader lines = reader(process)) {
            String line;
            while ((line = lines.readLine()) != null) {
                String field = line.trim();
                if (field.startsWith("mSystemAudioActivated:")) {
                    sawSystemAudio = true;
                    state.active = field.endsWith(": true");
                } else if (field.equals("mArcEstablished: true")) {
                    arc = true;
                } else if (field.equals("mEarcConnected: true")) {
                    earc = true;
                }
                Matcher match = HDMI_REPORT.matcher(line);
                if (match.matches()) {
                    int report = Integer.parseInt(match.group(1), 16);
                    state.volume = (report & 127) <= 100 ? report & 127 : -1;
                    state.muted = (report & 128) != 0;
                }
            }
        } finally {
            process.destroy();
        }
        if (!sawSystemAudio) {
            throw new IOException("HDMI Control Service dump unavailable for this application");
        }
        state.active &= arc || earc;
        return state;
    }

    private static Process openDump(String service) throws IOException {
        return new ProcessBuilder("/system/bin/dumpsys", "-t", "1", service)
            .redirectErrorStream(true).start();
    }

    private static BufferedReader reader(Process process) {
        return new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
    }

    private static long eventTime(String timestamp, ZonedDateTime now) {
        try {
            LocalDateTime event = LocalDateTime.parse(now.getYear() + "-" + timestamp, AUDIO_TIME);
            if (event.isAfter(now.toLocalDateTime().plusDays(1))) {
                event = event.minusYears(1);
            }
            return event.atZone(now.getZone()).toInstant().toEpochMilli();
        } catch (DateTimeException exception) {
            return 0;
        }
    }

    private static boolean isFresh(long eventMillis) {
        long age = System.currentTimeMillis() - eventMillis;
        return age >= 0 && age <= Bridge.REQUEST_MAX_AGE_MS;
    }
}
