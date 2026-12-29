package dev.arcvolume.castbridge;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Diagnostics {
    private Diagnostics() {}

    private static final String SPOTIFY = "com.spotify.tv.android";
    private static final long SPOTIFY_ECHO_MS = 150;
    private static final Pattern VOLUME_CHANGE = Pattern.compile(
        "^\\s*(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}:\\d{3}) "
            + "setStreamVolume\\(stream:STREAM_MUSIC index:(\\d{1,3}) flags:0x[0-9a-fA-F]+\\)"
            + " from (com\\.google\\.android\\.apps\\.mediashell|com\\.spotify\\.tv\\.android|android)\\s*$");
    private static final Pattern CAST_MUTE = Pattern.compile(
        "^\\s*(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}:\\d{3}) "
            + "adjustStreamVolume\\(stream:STREAM_MUSIC dir:ADJUST_(MUTE|UNMUTE) flags:0x[0-9a-fA-F]+\\)"
            + " from com\\.google\\.android\\.apps\\.mediashell\\s*$");
    private static final Pattern MUTE_SOURCE = Pattern.compile(
        "^\\s*(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}:\\d{3}) "
            + "adjustSuggestedStreamVolume\\(sugg:(?:USE_DEFAULT_STREAM_TYPE|STREAM_MUSIC) "
            + "dir:ADJUST_(MUTE|TOGGLE_MUTE|UNMUTE) flags:0x[0-9a-fA-F]+\\) from (.+?)\\s*$");
    private static final Pattern HDMI_REPORT = Pattern.compile(
        "^\\s*\\[R\\] time=.*? message=<Report Audio Status> 50:7A:([0-9A-Fa-f]{2})\\s*$");
    private static final DateTimeFormatter AUDIO_TIME =
        DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss:SSS", Locale.ROOT)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    static final class AudioState {
        boolean arc;
        long requestMillis;
        int requestedVolume;
        boolean fromSpotify;
        long muteMillis;
        long unmuteMillis;
        boolean undoQuickMute;
        long quickMuteMillis;
        long otherMuteMillis;
    }

    static final class HdmiState {
        boolean active;
        boolean muted;
        int volume = -1;
    }

    static AudioState readAudio() throws IOException {
        Process process = openDump("audio");
        try (BufferedReader lines = reader(process)) {
            AudioState result = parseAudio(lines, ZonedDateTime.now());
            requireSuccess(process);
            return result;
        } finally {
            process.destroy();
        }
    }

    static AudioState parseAudio(BufferedReader lines, ZonedDateTime wallTime) throws IOException {
        AudioState state = new AudioState();
        boolean music = false;
        boolean sawDevices = false;
        int lastVolume = -1;
        int previousVolume = -1;
        long reportMillis = 0;
        String line;
        while ((line = lines.readLine()) != null) {
            if (line.contains("DUMP TIMEOUT")) {
                throw new IOException("Incomplete diagnostics");
            }
            String field = line.trim();
            if (field.startsWith("- STREAM_")) {
                music = field.equals("- STREAM_MUSIC:");
            }
            if (music && field.startsWith("Devices:")) {
                sawDevices = true;
                state.arc = field.contains("hdmi_arc") || field.contains("hdmi_earc");
                music = false;
            }
            if (line.contains("adjustSuggestedStreamVolume(") && line.contains("MUTE")) {
                Matcher source = MUTE_SOURCE.matcher(line);
                if (source.matches()) {
                    long millis = eventTime(source.group(1), wallTime);
                    if ("MUTE".equals(source.group(2))
                            && "android/doubleVolumeDownToMute uid:1000".equals(source.group(3))) {
                        state.quickMuteMillis = Math.max(state.quickMuteMillis, millis);
                    } else {
                        state.otherMuteMillis = Math.max(state.otherMuteMillis, millis);
                    }
                }
            }
            if (!line.contains("StreamVolume(stream:STREAM_MUSIC")) {
                continue;
            }
            Matcher match = VOLUME_CHANGE.matcher(line);
            if (match.matches()) {
                long millis = eventTime(match.group(1), wallTime);
                int volume = Integer.parseInt(match.group(2));
                boolean report = "android".equals(match.group(3));
                boolean spotify = SPOTIFY.equals(match.group(3));
                // Spotify repeats the previous level right after a step. That echo is not a request.
                boolean echo = spotify && volume == previousVolume && millis - reportMillis <= SPOTIFY_ECHO_MS;
                if (report) {
                    previousVolume = lastVolume;
                    reportMillis = millis;
                }
                lastVolume = volume;
                if (!report && !echo && millis > 0 && millis >= state.requestMillis) {
                    state.requestMillis = millis;
                    state.fromSpotify = spotify;
                    state.requestedVolume = volume <= 100 ? volume : -1;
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
        if (!sawDevices) {
            throw new IOException("AudioService dump unavailable for this application");
        }
        return state;
    }

    static HdmiState readHdmi() throws IOException {
        Process process = openDump("hdmi_control");
        try (BufferedReader lines = reader(process)) {
            HdmiState result = parseHdmi(lines);
            requireSuccess(process);
            return result;
        } finally {
            process.destroy();
        }
    }

    static HdmiState parseHdmi(BufferedReader lines) throws IOException {
        HdmiState state = new HdmiState();
        boolean sawSystemAudio = false;
        boolean arc = false;
        boolean earc = false;
        String line;
        while ((line = lines.readLine()) != null) {
            if (line.contains("DUMP TIMEOUT")) {
                throw new IOException("Incomplete diagnostics");
            }
            String field = line.trim();
            if (field.startsWith("mSystemAudioActivated:")) {
                sawSystemAudio = true;
                state.active = field.endsWith(": true");
            } else if (field.equals("mArcEstablished: true")) {
                arc = true;
            } else if (field.equals("mEarcConnected: true")) {
                earc = true;
            }
            if (!line.contains("<Report Audio Status>")) {
                continue;
            }
            Matcher match = HDMI_REPORT.matcher(line);
            if (match.matches()) {
                int report = Integer.parseInt(match.group(1), 16);
                state.volume = (report & 127) <= 100 ? report & 127 : -1;
                state.muted = (report & 128) != 0;
            }
        }
        if (!sawSystemAudio) {
            throw new IOException("HDMI Control Service dump unavailable for this application");
        }
        state.active &= arc || earc;
        return state;
    }

    private static void requireSuccess(Process process) throws IOException {
        try {
            if (!process.waitFor(250, java.util.concurrent.TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                throw new IOException("Diagnostics failed");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Diagnostics interrupted", interrupted);
        }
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
            long millis = ZonedDateTime.ofLocal(event, now.getZone(), now.getOffset())
                .toInstant().toEpochMilli();
            return millis <= now.toInstant().toEpochMilli() ? millis : 0;
        } catch (DateTimeException exception) {
            return 0;
        }
    }
}
