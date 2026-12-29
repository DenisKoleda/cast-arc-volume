package dev.arcvolume.castbridge;

import dev.arcvolume.castbridge.Diagnostics.AudioState;
import dev.arcvolume.castbridge.Diagnostics.HdmiState;

/** Runs only on the service worker. Wall time identifies Cast events, elapsed time bounds CEC work. */
final class VolumeControl {
    enum Action { NONE, RAISE, LOWER, TOGGLE_MUTE, UNDO_QUICK_MUTE }

    private static final long REQUEST_MAX_AGE_MS = 3000;
    private static final long QUICK_MUTE_WINDOW_MS = 1100;
    private static final long REPORT_TIMEOUT_MS = 1500;
    private static final long STEP_TIMEOUT_MS = 4000;
    private static final long FOLLOW_TIMEOUT_MS = 45_000;
    private static final long REPORT_CHECK_MS = 60;
    private static final long MIN_STEP_INTERVAL_MS = 155;
    private static final long MUTE_SETTLE_MS = 525;
    private static final long REFRESH_DELAY_MS = 700;
    private static final long REFRESH_HOLD_MS = 1300;
    private static final int MAX_PENDING_STEPS = 2;
    private static final int MAX_LIMIT_CHECKS = 5;

    private long lastRequestMillis;
    private long lastMuteMillis;
    private long lastQuickMuteMillis;
    private long clockOffset;
    private int target = -1;
    private long followUntil;
    // With two steps in flight, a partial reply must not extend or expire the other step.
    private long stepDeadline;
    private long secondDeadline;
    private long nextStep;
    private Boolean desiredMute;
    private long muteCheckAt;
    private long muteDeadline;
    private boolean muteCorrectionSent;
    private int confirmedVolume;
    private int pendingSteps;
    private int stepDirection;
    private long refreshAt;
    private int limitChecks;
    int maxVolume = 100;
    long delay = -1;
    int status = R.string.status_starting;

    VolumeControl(long wall, long elapsed) {
        reset(wall, elapsed, R.string.status_starting);
    }

    void reset(long wall, long elapsed, int reason) {
        lastRequestMillis = lastMuteMillis = lastQuickMuteMillis = wall;
        clockOffset = wall - elapsed;
        nextStep = 0;
        stop(reason);
    }

    private Action stop(int reason) {
        desiredMute = null;
        refreshAt = 0;
        pendingSteps = 0;
        target = -1;
        delay = -1;
        status = reason;
        return Action.NONE;
    }

    // A remote press can cancel out a step towards the limit. Check again, but not endlessly.
    private Action interrupt(int reason, int volume) {
        stop(reason);
        if (volume > maxVolume && limitChecks < MAX_LIMIT_CHECKS) {
            limitChecks++;
            delay = REPORT_TIMEOUT_MS;
        }
        return Action.NONE;
    }

    private Action waitForReport() {
        delay = REPORT_CHECK_MS;
        return Action.NONE;
    }

    Action update(AudioState audio, HdmiState hdmi, long wall, long now) {
        delay = -1;
        if (Math.abs(wall - now - clockOffset) > REQUEST_MAX_AGE_MS) {
            reset(wall, now, R.string.status_waiting_cast);
        }
        long muteTime = Math.max(audio.muteMillis, audio.unmuteMillis);
        boolean newMute = muteTime > lastMuteMillis && fresh(wall, muteTime);
        boolean newLevel = audio.requestMillis > lastRequestMillis && fresh(wall, audio.requestMillis);
        lastMuteMillis = Math.max(lastMuteMillis, muteTime);
        lastRequestMillis = Math.max(lastRequestMillis, audio.requestMillis);

        long quick = audio.quickMuteMillis;
        boolean newShortcut = quick > lastQuickMuteMillis && fresh(wall, quick);
        boolean undo = newShortcut && audio.undoQuickMute && hdmi.muted && hdmi.volume > 0
            && quick > audio.otherMuteMillis && quick > muteTime && quick > audio.requestMillis
            && wall - quick <= QUICK_MUTE_WINDOW_MS;
        if (hdmi.muted || !audio.arc || !hdmi.active || hdmi.volume < 0 || !audio.undoQuickMute) {
            lastQuickMuteMillis = Math.max(lastQuickMuteMillis, quick);
        }
        if (!audio.arc || !hdmi.active) {
            return stop(R.string.status_waiting_arc);
        }
        if (hdmi.volume < 0 || hdmi.volume > 100) {
            return stop(R.string.status_soundbar_unavailable);
        }
        // Only undo a fresh Xiaomi shortcut on a confirmed transition. Never retry a toggle.
        if (undo) {
            stop(R.string.status_checking_mute);
            delay = 400;
            return Action.UNDO_QUICK_MUTE;
        }
        // The remote can mute while a Cast step or an unmute confirmation is still pending.
        if (newShortcut) {
            stop(R.string.status_remote_override);
            newMute &= muteTime > quick;
            newLevel &= audio.requestMillis > quick;
        }
        if (newMute) {
            boolean mute = muteTime == audio.muteMillis;
            if (mute) {
                stop(R.string.status_checking_mute);
            }
            desiredMute = mute;
            muteCheckAt = now + Math.max(0, MUTE_SETTLE_MS - (wall - muteTime));
            muteDeadline = muteCheckAt + REPORT_TIMEOUT_MS;
            muteCorrectionSent = false;
        }
        if (newLevel && audio.requestMillis > audio.muteMillis) {
            if (audio.requestedVolume < 0 || audio.requestedVolume > 100) {
                return stop(R.string.status_request_failed);
            }
            target = audio.requestedVolume;
            followUntil = now + FOLLOW_TIMEOUT_MS;
            refreshAt = !audio.fromSpotify && target > maxVolume && hdmi.volume == maxVolume && pendingSteps == 0
                ? now + REFRESH_DELAY_MS : 0;
        }
        target = Math.min(target, maxVolume);
        if (desiredMute != null) {
            status = R.string.status_checking_mute;
            if (now < muteCheckAt) {
                return waitForReport();
            }
            if (now >= muteDeadline) {
                return stop(R.string.status_mute_unconfirmed);
            }
            if (hdmi.muted != desiredMute) {
                delay = REPORT_CHECK_MS;
                if (muteCorrectionSent) {
                    return Action.NONE;
                }
                // Xiaomi sends the same toggle for both directions. Never repeat an unconfirmed toggle.
                muteCorrectionSent = true;
                return Action.TOGGLE_MUTE;
            }
            desiredMute = null;
        }
        if (hdmi.muted) {
            return stop(R.string.status_muted);
        }
        if (hdmi.volume <= maxVolume) {
            limitChecks = 0;
        } else if (target < 0) {
            target = maxVolume;
            followUntil = now + FOLLOW_TIMEOUT_MS;
        }
        if (target < 0) {
            return stop(R.string.status_ready);
        }
        if (now >= followUntil) {
            return stop(R.string.status_waiting_cast);
        }
        status = R.string.status_adjusting;
        if (pendingSteps > 0) {
            if (now >= stepDeadline) {
                return interrupt(R.string.status_step_unconfirmed, hdmi.volume);
            }
            int movement = (hdmi.volume - confirmedVolume) * stepDirection;
            if (movement < 0 || movement > pendingSteps) {
                return interrupt(R.string.status_remote_override, hdmi.volume);
            }
            pendingSteps -= movement;
            if (movement > 0 && pendingSteps > 0) {
                stepDeadline = secondDeadline;
            }
        }
        confirmedVolume = hdmi.volume;
        if (pendingSteps == 0 && confirmedVolume == target) {
            if (refreshAt == 0) {
                return stop(R.string.status_ready);
            }
            if (now < refreshAt) {
                delay = refreshAt - now;
                return Action.NONE;
            }
            // Cast keeps showing a level above the limit until the volume moves. Step down and back once.
            boolean lower = target == maxVolume;
            target = lower ? maxVolume - 1 : maxVolume;
            refreshAt = lower ? now + REFRESH_HOLD_MS : 0;
        }
        int projected = confirmedVolume + pendingSteps * stepDirection;
        int direction = Integer.compare(target, projected);
        if (pendingSteps >= MAX_PENDING_STEPS || (pendingSteps > 0 && direction != stepDirection)) {
            return waitForReport();
        }
        if (now < nextStep) {
            delay = Math.min(REPORT_CHECK_MS, nextStep - now);
            return Action.NONE;
        }
        if (pendingSteps == 0) {
            stepDeadline = now + STEP_TIMEOUT_MS;
        } else {
            secondDeadline = now + STEP_TIMEOUT_MS;
        }
        pendingSteps++;
        stepDirection = direction;
        nextStep = now + MIN_STEP_INTERVAL_MS;
        delay = REPORT_CHECK_MS;
        return direction > 0 ? Action.RAISE : Action.LOWER;
    }

    private static boolean fresh(long wall, long event) {
        return event > 0 && wall >= event && wall - event <= REQUEST_MAX_AGE_MS;
    }
}
