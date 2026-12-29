package dev.arcvolume.castbridge;

import static dev.arcvolume.castbridge.VolumeControl.Action.*;
import static org.junit.Assert.*;

import dev.arcvolume.castbridge.Diagnostics.AudioState;
import dev.arcvolume.castbridge.Diagnostics.HdmiState;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.time.ZonedDateTime;
import org.junit.Test;

public final class VolumeControlTest {
    private static final long START = 1_800_000_000_000L;
    private static final String MUSIC = "- STREAM_MUSIC:\n   Devices: hdmi_arc(40000)\n";
    private static final String CAST = " flags:0x2000) from com.google.android.apps.mediashell\n";
    private static final String SET = " setStreamVolume(stream:STREAM_MUSIC index:";
    private static final String HDMI = "  mSystemAudioActivated: true\n    mArcEstablished: true\n";
    private static final String REPORT = "    [R] time=2026-12-14 21:24:26 message=<Report Audio Status> 50:7A:";
    private final VolumeControl control = new VolumeControl(START, 0);
    private final AudioState audio = new AudioState();
    private final HdmiState hdmi = new HdmiState();

    public VolumeControlTest() {
        audio.arc = hdmi.active = true;
        hdmi.volume = 18;
    }

    private VolumeControl.Action at(long elapsed) {
        return control.update(audio, hdmi, START + elapsed, elapsed);
    }

    private void request(int volume, int ms) {
        audio.requestedVolume = volume;
        audio.requestMillis = START + ms;
    }

    private static BufferedReader lines(String text) {
        return new BufferedReader(new StringReader(text));
    }

    @Test public void acceptsOnlyMusicCastAndHandlesNewYear() throws IOException {
        ZonedDateTime now = ZonedDateTime.parse("2027-01-01T00:00:01+04:00");
        AudioState parsed = Diagnostics.parseAudio(lines(MUSIC + "12-31 23:59:59:900" + SET + 21 + CAST
            + "01-01 00:00:00:020" + SET + 60 + CAST.replace("mediashell", "other")
            + "01-01 00:00:00:040" + SET.replace("MUSIC", "ALARM") + 50 + CAST
            + "01-01 00:00:05:000" + SET + 85 + CAST), now);
        assertTrue(parsed.arc);
        assertEquals(21, parsed.requestedVolume);
        assertEquals(now.toInstant().toEpochMilli() - 1100, parsed.requestMillis);
    }

    @Test public void acceptsSpotifyRequestButNotItsEcho() throws IOException {
        ZonedDateTime now = ZonedDateTime.parse("2027-01-01T00:00:03Z");
        String android = " flags:0x2001) from android\n";
        String spotify = " flags:0x0) from com.spotify.tv.android\n";
        String request = MUSIC + "01-01 00:00:01:000" + SET + 9 + android + "01-01 00:00:01:500" + SET + 16 + spotify
            + "01-01 00:00:01:680" + SET + 9 + android + "01-01 00:00:02:000" + SET + 10 + android;
        AudioState parsed = Diagnostics.parseAudio(lines(request + "01-01 00:00:02:040" + SET + 9 + spotify), now);
        assertEquals(16, parsed.requestedVolume);
        assertTrue(parsed.fromSpotify);
        parsed = Diagnostics.parseAudio(lines(request + "01-01 00:00:02:900" + SET + 9 + spotify), now);
        assertEquals(9, parsed.requestedVolume);
    }

    @Test public void parsesMuteAndUnmute() throws IOException {
        String adjust = " adjustStreamVolume(stream:STREAM_MUSIC dir:ADJUST_";
        AudioState state = Diagnostics.parseAudio(lines(MUSIC + "01-01 00:00:00:100" + adjust + "MUTE" + CAST
            + "01-01 00:00:00:500" + adjust + "UNMUTE" + CAST), ZonedDateTime.parse("2027-01-01T00:00:01Z"));
        assertTrue(state.muteMillis > 0);
        assertEquals(400, state.unmuteMillis - state.muteMillis);
    }

    @Test public void invalidLevelDoesNotResurrectOlderRequest() throws IOException {
        AudioState state = Diagnostics.parseAudio(lines(MUSIC + "01-01 00:00:00:100" + SET + 80 + CAST
            + "01-01 00:00:00:200" + SET + 101 + CAST), ZonedDateTime.parse("2027-01-01T00:00:01Z"));
        assertEquals(-1, state.requestedVolume);
    }

    @Test public void otherStreamsCannotSelectArc() throws IOException {
        AudioState state = Diagnostics.parseAudio(lines(MUSIC.replace("hdmi_arc", "speaker")
            + "- STREAM_ALARM:\n Devices: hdmi_arc\n"), ZonedDateTime.now());
        assertFalse(state.arc);
    }

    @Test public void missingDeviceSectionFailsClosed() {
        assertThrows(IOException.class, () -> Diagnostics.parseAudio(lines("- STREAM_MUSIC:\n"), ZonedDateTime.now()));
    }

    @Test public void acceptsLatestInboundReportAndMuteBit() throws IOException {
        HdmiState state = Diagnostics.parseHdmi(lines(HDMI + REPORT + "11\n" + REPORT + "92\n"
            + REPORT.replace("[R]", "[S]") + "30\n"));
        assertTrue(state.active && state.muted);
        assertEquals(18, state.volume);
    }

    @Test public void unknownCecVolumeIsNotAValidLevel() throws IOException {
        assertEquals(-1, Diagnostics.parseHdmi(lines(HDMI + REPORT + "7F")).volume);
        assertEquals(-1, Diagnostics.parseHdmi(lines(HDMI + REPORT + "ff")).volume);
    }

    @Test public void earcAlsoRequiresSystemAudio() throws IOException {
        String earc = HDMI.replace("mArcEstablished", "mEarcConnected") + REPORT + "64";
        assertTrue(Diagnostics.parseHdmi(lines(earc)).active);
        assertFalse(Diagnostics.parseHdmi(lines(earc.replace("Activated: true", "Activated: false"))).active);
    }

    @Test public void incompleteDiagnosticsFailClosed() {
        assertThrows(IOException.class, () -> Diagnostics.parseHdmi(lines(REPORT + "10")));
        assertThrows(IOException.class, () -> Diagnostics.parseHdmi(lines(HDMI + "DUMP TIMEOUT")));
    }

    @Test public void noReplayAtStartOrAfterExpiry() {
        request(80, 0);
        assertEquals(NONE, at(10));
        request(80, 100);
        assertEquals(NONE, at(3101));
        assertEquals(-1, control.delay);
    }

    @Test public void twoUnconfirmedStepsAtMostAndTimeout() {
        request(70, 10);
        assertEquals(RAISE, at(10));
        assertEquals(NONE, at(164));
        assertEquals(RAISE, at(165));
        assertEquals(NONE, at(400));
        assertEquals(NONE, at(4010));
        assertEquals(-1, control.delay);
        assertEquals(R.string.status_step_unconfirmed, control.status);
        assertEquals(NONE, at(4100));
    }

    @Test public void noOvershootOrReplayAfterConfirmation() {
        request(19, 10);
        assertEquals(RAISE, at(10));
        assertEquals(NONE, at(200));
        hdmi.volume = 19;
        assertEquals(NONE, at(230));
        assertEquals(-1, control.delay);
        hdmi.volume = 25;
        assertEquals(NONE, at(300));
    }

    @Test public void reversalWaitsForOutstandingStep() {
        request(20, 10);
        assertEquals(RAISE, at(10));
        request(5, 25);
        assertEquals(NONE, at(200));
        hdmi.volume = 19;
        assertEquals(LOWER, at(250));
    }

    @Test public void remoteTakesPrecedence() {
        request(60, 10);
        assertEquals(RAISE, at(10));
        hdmi.volume = 16;
        assertEquals(NONE, at(200));
        assertEquals(R.string.status_remote_override, control.status);
        assertEquals(NONE, at(400));
    }

    @Test public void muteCancelsLevelAndCorrectsOnlyOnce() {
        request(25, 10);
        audio.muteMillis = START + 15;
        assertEquals(NONE, at(15));
        assertEquals(TOGGLE_MUTE, at(540));
        assertEquals(NONE, at(700));
        assertEquals(NONE, at(2040));
        assertEquals(R.string.status_mute_unconfirmed, control.status);
        assertEquals(-1, control.delay);
    }

    @Test public void unmuteConfirmedWithoutDoubleToggle() {
        hdmi.muted = true;
        audio.unmuteMillis = START + 10;
        assertEquals(NONE, at(10));
        hdmi.muted = false;
        assertEquals(NONE, at(550));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void disconnectCancelsPendingCommandAndRestoresStatus() {
        request(80, 10);
        assertEquals(RAISE, at(10));
        audio.arc = false;
        assertEquals(NONE, at(100));
        assertEquals(R.string.status_waiting_arc, control.status);
        audio.arc = true;
        assertEquals(NONE, at(300));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void unavailableHdmiDoesNotReplayOnReconnect() {
        hdmi.active = false;
        request(35, 10);
        assertEquals(NONE, at(10));
        hdmi.active = true;
        assertEquals(NONE, at(200));
    }

    @Test public void clockCorrectionDoesNotLockOutNextRequest() {
        assertEquals(NONE, control.update(audio, hdmi, START - 60000, 0));
        request(15, -59990);
        assertEquals(LOWER, control.update(audio, hdmi, START - 59990, 10));
    }

    @Test public void continuousAcknowledgementsKeepLongMovesAlive() {
        request(40, 10);
        assertEquals(RAISE, at(10));
        assertEquals(RAISE, at(170));
        for (int step = 1; step <= 20; step++) {
            hdmi.volume++;
            assertEquals(RAISE, at(170 + step * 160));
        }
        hdmi.volume = 40;
        assertEquals(NONE, at(3600));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void muteFollowedByUnmuteNeverReplaysThePreMuteLevel() {
        request(80, 10);
        audio.muteMillis = START + 20;
        audio.unmuteMillis = START + 150;
        assertEquals(NONE, at(750));
        assertEquals(-1, control.delay);
    }

    @Test public void lateConfirmationCannotResumeAnExpiredMove() {
        request(70, 10);
        assertEquals(RAISE, at(10));
        hdmi.volume++;
        assertEquals(NONE, at(4200));
        assertEquals(-1, control.delay);
    }

    @Test public void slowReplyDoesNotEndTheMove() {
        request(20, 10);
        assertEquals(RAISE, at(10));
        assertEquals(RAISE, at(170));
        assertEquals(NONE, at(1800));
        hdmi.volume = 20;
        assertEquals(NONE, at(1900));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void pendingTargetCannotOutliveTheWholeRequest() {
        request(80, 10);
        assertEquals(RAISE, at(10));
        hdmi.volume++;
        assertEquals(NONE, at(45010));
        assertEquals(-1, control.delay);
        assertEquals(R.string.status_waiting_cast, control.status);
    }

    @Test public void requestAboveLimitStopsAtLimit() {
        control.maxVolume = 19;
        request(60, 10);
        assertEquals(RAISE, at(10));
        assertEquals(NONE, at(170));
        hdmi.volume = 19;
        assertEquals(NONE, at(250));
        assertEquals(R.string.status_ready, control.status);
        assertEquals(-1, control.delay);
    }

    @Test public void levelAboveLimitIsLoweredWithoutARequest() {
        control.maxVolume = 17;
        assertEquals(LOWER, at(10));
        hdmi.volume = 17;
        assertEquals(NONE, at(250));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void remoteAboveLimitIsCheckedAgain() {
        control.maxVolume = 17;
        assertEquals(LOWER, at(10));
        hdmi.volume = 19;
        assertEquals(NONE, at(100));
        assertEquals(R.string.status_remote_override, control.status);
        assertEquals(1500, control.delay);
        assertEquals(LOWER, at(1600));
    }

    @Test public void unansweredStepsTowardsTheLimitStop() {
        control.maxVolume = 17;
        int steps = 0;
        for (int ms = 10; ms < 60000; ms += 100) {
            steps += at(ms) == LOWER ? 1 : 0;
            if (control.delay < 0) {
                break;
            }
        }
        assertEquals(6, steps);
        assertEquals(-1, control.delay);
    }

    @Test public void lowerLimitAppliesDuringAMove() {
        request(60, 10);
        assertEquals(RAISE, at(10));
        control.maxVolume = 19;
        hdmi.volume = 19;
        assertEquals(NONE, at(250));
        assertEquals(R.string.status_ready, control.status);
    }

    @Test public void requestAboveLimitAtLimitStepsDownAndBackOnce() {
        control.maxVolume = 18;
        request(60, 10);
        assertEquals(NONE, at(10));
        request(70, 500);
        assertEquals(NONE, at(500));
        assertEquals(NONE, at(1100));
        assertEquals(100, control.delay);
        assertEquals(LOWER, at(1200));
        hdmi.volume = 17;
        assertEquals(NONE, at(1500));
        assertEquals(RAISE, at(2500));
        hdmi.volume = 18;
        assertEquals(NONE, at(2800));
        assertEquals(R.string.status_ready, control.status);
        assertEquals(-1, control.delay);
    }

    @Test public void spotifyRequestAboveLimitAtLimitSendsNothing() {
        control.maxVolume = 18;
        audio.fromSpotify = true;
        request(60, 10);
        assertEquals(NONE, at(10));
        assertEquals(R.string.status_ready, control.status);
        assertEquals(-1, control.delay);
    }

    @Test public void identifiesOnlySystemQuickMute() throws IOException {
        String event = " adjustSuggestedStreamVolume(sugg:USE_DEFAULT_STREAM_TYPE dir:ADJUST_MUTE "
            + "flags:0x1005) from android/doubleVolumeDownToMute uid:1000\n";
        AudioState parsed = Diagnostics.parseAudio(lines(MUSIC + "12-14 22:12:30:956" + event
            + "12-14 22:12:31:010" + event.replace("uid:1000", "uid:10001")
            + "12-14 22:12:31:030" + event.replace("doubleVolumeDownToMute", "WindowManager")),
            ZonedDateTime.parse("2026-12-14T22:12:31.300+04:00"));
        assertTrue(parsed.quickMuteMillis > 0);
        assertEquals(74, parsed.otherMuteMillis - parsed.quickMuteMillis);
    }

    @Test public void correctsOnlyOnceAfterHdmiConfirmation() {
        audio.undoQuickMute = true;
        audio.quickMuteMillis = START + 10;
        assertEquals(NONE, at(50));
        hdmi.muted = true;
        assertEquals(UNDO_QUICK_MUTE, at(340));
        assertEquals(NONE, at(500));
        assertEquals(-1, control.delay);
    }

    @Test public void disabledOptionNeverUnmutes() {
        audio.quickMuteMillis = START + 10;
        hdmi.muted = true;
        assertEquals(NONE, at(350));
        audio.undoQuickMute = true;
        assertEquals(NONE, at(500));
    }

    @Test public void staleShortcutCannotUndoLaterMute() {
        audio.undoQuickMute = true;
        audio.quickMuteMillis = START + 10;
        hdmi.muted = true;
        assertEquals(NONE, at(1200));
    }

    @Test public void explicitRemoteMuteWinsOverShortcut() {
        audio.undoQuickMute = true;
        audio.quickMuteMillis = START + 10;
        audio.otherMuteMillis = START + 60;
        hdmi.muted = true;
        assertEquals(NONE, at(400));
    }

    @Test public void explicitCastMuteWinsOverShortcut() {
        audio.undoQuickMute = true;
        audio.quickMuteMillis = START + 10;
        audio.muteMillis = START + 40;
        hdmi.muted = true;
        assertEquals(NONE, at(620));
        assertEquals(R.string.status_muted, control.status);
    }

    @Test public void doublePressOverridesPendingCastUnmute() {
        audio.unmuteMillis = START + 10;
        assertEquals(NONE, at(20));
        audio.quickMuteMillis = START + 160;
        hdmi.muted = true;
        assertEquals(NONE, at(600));
        assertEquals(R.string.status_muted, control.status);
        assertEquals(NONE, at(1500));
        assertEquals(-1, control.delay);
    }

    @Test public void doublePressStopsCastStepsBeforeHdmiAcknowledgement() {
        request(25, 10);
        assertEquals(RAISE, at(15));
        audio.quickMuteMillis = START + 100;
        hdmi.volume = 19;
        assertEquals(NONE, at(200));
        hdmi.muted = true;
        assertEquals(NONE, at(440));
        assertEquals(R.string.status_muted, control.status);
    }

    @Test public void newCastUnmuteAfterDoublePressStillWorks() {
        audio.quickMuteMillis = START + 50;
        hdmi.muted = true;
        assertEquals(NONE, at(350));
        audio.unmuteMillis = START + 500;
        assertEquals(TOGGLE_MUTE, at(1100));
    }
}
