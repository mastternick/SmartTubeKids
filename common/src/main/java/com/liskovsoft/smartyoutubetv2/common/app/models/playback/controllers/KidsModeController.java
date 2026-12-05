package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import android.app.Activity;

import com.liskovsoft.mediaserviceinterfaces.data.MediaGroup;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.BrowsePresenter;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.PlaybackPresenter;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;
import com.liskovsoft.smartyoutubetv2.common.misc.KidsBedtime;
import com.liskovsoft.smartyoutubetv2.common.misc.KidsQuotaWindow;
import com.liskovsoft.smartyoutubetv2.common.misc.KidsScreenHelper;
import com.liskovsoft.smartyoutubetv2.common.misc.KidsTimeUpLock;
import com.liskovsoft.smartyoutubetv2.common.misc.KidsWarningBanner;
import com.liskovsoft.smartyoutubetv2.common.misc.MotherActivity;
import com.liskovsoft.smartyoutubetv2.common.misc.TickleManager;
import com.liskovsoft.smartyoutubetv2.common.prefs.KidsModeData;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.youtubeapi.service.internal.MediaServiceData;

/**
 * KIDS: Kids Mode controller — implements the Calm Exit concept.
 *
 * Responsibilities:
 *  - Count real watch minutes inside the current reset window (see KidsQuotaWindow).
 *  - Countdown badge: remaining time in the top-right corner once the parent-configured
 *    lead time is reached (KidsCountdownBadge).
 *  - Calm exit warnings at -5 / -2 / -1 minutes before limit.
 *  - Hard stop: current video always finishes, then playback closes (no cliffhanger mid-video).
 *  - KIDS force stop (optional): the clip is cut the instant the limit expires and the
 *    screen stays black behind a PIN gate (see KidsTimeUpLock).
 *  - Block Shorts at open time when block-shorts is active.
 *
 * Design note: all persistent state lives in KidsModeData; this controller only
 * tracks in-memory play markers and warning flags.
 */
public class KidsModeController extends BasePlayerController implements TickleManager.TickleListener {
    private static final String TAG = KidsModeController.class.getSimpleName();

    // KIDS FIX: while playing, TickleManager fires every ~60s, so a real watched
    // delta never exceeds ~1 min. Anything much bigger means the process was frozen
    // (TV standby/doze), not the child watching — such gaps must never be counted.
    // The old 12h guard let an entire overnight standby gap (< 12h) pass through and
    // credited it to the NEW window right after the reset — that is why the counter
    // appeared to "not reset" and the limit looked exhausted all day.
    private static final long MAX_REAL_PLAY_GAP_MS = 3 * 60_000L;

    private KidsModeData mKidsData;
    private long mLastPlayStartMs; // 0 = not playing
    private boolean mWarned5;
    private boolean mWarned2;
    private boolean mWarned1;
    // KIDS v1.10: with force-stop OFF the exhausted clip keeps playing, so the ~60 s tickle
    // reaches the time-up message again — show it once per window.
    private boolean mTimeUpShown;
    private boolean mIsCalmExitInProgress; // KIDS: guard against double fade (onPlayEnd may fire twice)
    // KIDS: exact hard-stop watchdog. Tickle granularity is one minute, which is too
    // coarse for "stop immediately when the timer expires", so while the clip plays we
    // also post a task for the exact remaining time (re-synced on every tickle/play).
    private final Runnable mExpireTask = this::onTimerExpired;

    @Override
    public void onInit() {
        mKidsData = KidsModeData.instance(getContext());
        TickleManager.instance().addListener(this);
        applyRestrictions(); // KIDS: keep global content filters in sync with kids settings
    }

    /**
     * KIDS: apply/remove global content restrictions driven by Kids Mode.
     * Uses the same mechanisms as the built-in "hide shorts" settings.
     */
    public void applyRestrictions() {
        if (mKidsData == null || getContext() == null) {
            return;
        }

        boolean blockShorts = mKidsData.isBlockShortsActive();
        MediaServiceData.instance().setContentHidden(MediaServiceData.CONTENT_SHORTS_ALL, blockShorts);

        // KIDS AC3: hide the Shorts tab only while Kids Mode is ON (the block-shorts switch
        // itself just filters content). With Kids OFF the controller no longer touches the tab,
        // so the user's manual sidebar setup is kept (the old line force-enabled Shorts).
        if (mKidsData.isEnabled()) {
            BrowsePresenter.instance(getContext()).enableSection(MediaGroup.TYPE_SHORTS, false);
        }
    }

    @Override
    public void onFinish() {
        TickleManager.instance().removeListener(this);
        stopCounting();
        Utils.removeCallbacks(mExpireTask);
    }

    @Override
    public void onNewVideo(Video item) {
        if (item == null || mKidsData == null || !mKidsData.isEnabled()) {
            return;
        }

        // KIDS: block shorts
        if (mKidsData.isBlockShortsActive() && item.isShorts) {
            MessageHelpers.showMessage(getContext(), R.string.kids_shorts_blocked);
            Utils.post(() -> PlaybackPresenter.instance(getContext()).forceFinish());
            return;
        }

        // KIDS: daily limit already reached — don't start new videos
        if (isTimeExpired()) {
            // KIDS v1.11/v1.16: with "stop immediately" OFF the running clip is still allowed to
            // finish, but a REFUSED new clip inside the night window — or with the Mile Marker
            // car on — must end on the gate exactly like the hard stop.
            if (isForceStopActive() || isBedtimeLockDue() || isMileMarkerLockDue()) {
                // KIDS: hard stop / night window — never even start the clip, lock the screen instead
                forceStopSession();
                return;
            }

            showTimeUpMessage();
            // KIDS: calm fade to black, then back to the previous screen (stays black)
            final Activity activity = getActivity();
            final PlaybackPresenter presenter = PlaybackPresenter.instance(getContext());
            if (activity != null) {
                KidsScreenHelper.fadeToBlack(activity, () -> {
                    KidsScreenHelper.setPendingScreenOff();
                    presenter.forceFinish();
                });
            } else {
                Utils.post(presenter::forceFinish);
            }
        }
    }

    @Override
    public void onVideoLoaded(Video item) {
        // KIDS: a locked time-up screen must survive any load attempt — releasing it
        // here would hand the child back the playlist without the PIN.
        if (KidsTimeUpLock.isLocked()) {
            // Keep it silent and get rid of the player (posted: the view may still init)
            if (getPlayer() != null && getPlayer().isEngineInitialized()) {
                getPlayer().setPlayWhenReady(false);
            }

            Utils.post(() -> PlaybackPresenter.instance(getContext()).forceFinish());
            return;
        }

        if (isTimeExpired() && isForceStopActive()) {
            forceStopSession();
            return;
        }

        // KIDS: a new video woke us up - clear any calm-exit black screen state
        mIsCalmExitInProgress = false;
        Activity activity = getActivity();
        if (activity != null) {
            KidsScreenHelper.clearPendingScreenOff();
            KidsScreenHelper.hideBlackScreen(activity);
        }

        // KIDS: apply user brightness override while the player is visible
        KidsScreenHelper.applyBrightness(activity);
    }

    @Override
    public void onPlay() {
        if (isActive()) {
            // KIDS v1.10: two halves, both about a pause anchored while the child was not watching.
            // (a) A pause that already elapsed during the stop must roll the window over BEFORE
            // the clip resumes — rolling after the flag is dropped would lose the elapsed pause.
            resetWindowIfNeeded();
            // (b) A pause that is still running stops counting now that the child watches again.
            // The anchor stays, but without the inCooldown flag it is not a boundary, so no
            // mid-clip rollover; the next stopCounting() re-anchors the full pause. With
            // force-stop ON the anchor is kept, so the gate still opens one interval after the cut.
            if (!isForceStopActive() && mKidsData.isInCooldown() && mKidsData.getUsedMs() >= getLimitMs()) {
                mKidsData.clearCooldown();
            }
            mLastPlayStartMs = System.currentTimeMillis();
            scheduleForceStop(); // KIDS: paused time isn't counted, so (re)arm on every play
        }
    }

    @Override
    public void onPause() {
        // KIDS FIX: paused time is not watched time — flush what was played and
        // clear the marker, so a later wake-from-standby tickle can't credit the
        // whole pause/standby period to the child (onPlay restarts counting).
        stopCounting();
        cancelForceStop(); // KIDS: nothing is being watched, so nothing can expire
    }

    @Override
    public void onPlayEnd() {
        stopCounting();
        cancelForceStop();
    }

    @Override
    public void onEngineReleased() {
        stopCounting();
        cancelForceStop();
        armGateIfPlayerLeft();
    }

    /**
     * KIDS v1.16.1: the child left the player (BACK) with the quota spent, "Stop immediately" OFF
     * and the car / night gate due — the exhausted clip was allowed to run, but the screen it lands
     * on must show the gate now, not only on the next refused clip. Runs after
     * {@code stopCounting()} so the pause anchor the car is drawn from is already written.
     *
     * "Player left" = the player is no longer the top view: BACK/finish pops it from the view
     * stack ({@code ViewManager.startParentView}) BEFORE the engine is released. Mid-session
     * releases (engine restart, format reload, another clip, standby onStop) keep PlaybackView on
     * top, so the clip keeps playing. Already locked (force stop / natural end armed first) =
     * no-op, so nothing is armed or finished twice.
     */
    private void armGateIfPlayerLeft() {
        if (KidsTimeUpLock.isLocked() || mKidsData == null || !mKidsData.isEnabled()) {
            return;
        }

        if (getViewManager().getTopView() == PlaybackView.class) {
            return; // still in the player: restart / reload / standby, not a leave
        }

        if (isTimeExpired() && (isBedtimeLockDue() || isMileMarkerLockDue())) {
            armTimeUpGate(MotherActivity.getResumedActivity());
        }
    }

    /**
     * Called from VideoLoaderController.onPlayEnd (KIDS hook) via getController().
     * @return true if playback must NOT continue to the next video.
     *
     * Rule: explicit playlists chosen by the parent keep playing (a compilation
     * shouldn't stop after every clip). Blocked recommendations only kill the
     * auto-next from suggestions. Expired timer always stops.
     */
    public boolean shouldStopAfterVideo() {
        if (mKidsData == null || !mKidsData.isEnabled()) {
            return false;
        }

        // KIDS v1.7.5: the end-of-video lock mode never plays the next clip — the screen
        // goes black behind the PIN gate instead (see onVideoSessionEnd).
        if (KidsTimeUpLock.isLockAtEndActive(getContext())) {
            return true;
        }

        if (isTimeExpired()) {
            return true;
        }

        Video video = getVideo();

        return mKidsData.isAutoNextBlocked() && (video == null || !video.hasPlaylist());
    }

    /**
     * Called when the current video has ended and the session must stop.
     * KIDS Calm Exit: fade to black over ~2s, then return to the previous screen
     * (playlist/browse) which stays black until the first key press.
     */
    public void onVideoSessionEnd() {
        if (KidsTimeUpLock.isLocked()) {
            return; // KIDS: force stop already ended the session, the screen is PIN-locked
        }

        if (mIsCalmExitInProgress) {
            return; // fade already running
        }

        mIsCalmExitInProgress = true;

        accumulatePlayTime();

        // KIDS v1.7.5: "Lock at end" playback mode — the clip reached its end, so stop on
        // the PIN-locked black screen exactly like the daily-limit hard stop does. Same
        // gate, same 10 escape presses, same PIN; only the trigger differs.
        if (KidsTimeUpLock.isLockAtEndActive(getContext())) {
            lockScreenAtVideoEnd();
            return;
        }

        // KIDS: the clip ran to its natural end with the quota full and the hard stop
        // armed (e.g. the switch was turned on mid-clip) → lock the screen exactly like
        // the watchdog does, instead of the calm fade back to the playlist.
        // KIDS v1.11: inside the night window the exhausted clip ends on the night gate even
        // with the switch OFF — the cat, then the switched-off black screen, locked.
        // KIDS v1.16: the same for the Mile Marker car (this was the reported bug: with the
        // switch OFF the car never appeared, only the calm exit).
        if (isTimeExpired() && (isForceStopActive() || isBedtimeLockDue() || isMileMarkerLockDue())) {
            forceStopSession();
            return;
        }

        if (isTimeExpired()) {
            showTimeUpMessage();
        }

        final Activity activity = getActivity();
        final PlaybackPresenter presenter = PlaybackPresenter.instance(getContext());

        Runnable returnToBrowse = () -> {
            KidsScreenHelper.setPendingScreenOff();

            // Go back to the previous view (browse/playlist) instead of exiting the app
            presenter.forceFinish();
        };

        if (activity != null) {
            KidsScreenHelper.fadeToBlack(activity, returnToBrowse);
        } else {
            returnToBrowse.run();
        }
    }

    // --- Tickle: runs about once a minute while the app is open ---

    @Override
    public void onTickle() {
        if (!isActive()) {
            return;
        }

        // KIDS FIX: roll the window over even when nothing is playing, so warnings and
        // the time-up message use the fresh quota right after a reset boundary.
        resetWindowIfNeeded();
        accumulatePlayTime();
        // KIDS v1.10: an exhaustion reached while nothing is playing (e.g. after a process
        // restart, or a quota spent to the last ms) has no stop event to anchor it — the idle
        // tickle anchors the pause instead.
        anchorCooldownIfNeeded();
        checkWarnings();

        // KIDS: keep the exact hard-stop watchdog aligned with the freshly counted time
        scheduleForceStop();
    }

    // --- Internals ---

    private boolean isActive() {
        return mKidsData != null && mKidsData.isEnabled() && mKidsData.getTimerMinutes() > 0;
    }

    /**
     * KIDS: hard stop armed? Kids Mode on + "stop immediately" on + a PIN to unlock
     * the black screen with (without a PIN the gate would trap everybody).
     */
    private boolean isForceStopActive() {
        return KidsTimeUpLock.isForceStopActive(getContext());
    }

    /**
     * KIDS v1.11: the night lock is due — inside the "night scene after" window AND no parent gate
     * authorization in effect. `KidsTimeUpLock.isGateUnlocked()` is the same 10-minute window that
     * suspends the hard stop, so a parent who just typed the PIN is not re-locked by the next video.
     */
    private boolean isBedtimeLockDue() {
        return mKidsData != null
                && !KidsTimeUpLock.isGateUnlocked()
                && KidsBedtime.isNight(mKidsData.getBedtimeMinutes(),
                        KidsBedtime.minutesOfDay(System.currentTimeMillis()));
    }

    /**
     * KIDS v1.16: the car lock is due — Mile Marker on, Kids gate base (Kids Mode + PIN) and no
     * parent gate authorization in effect. Mirrors {@link #isBedtimeLockDue()}; the predicate
     * lives in {@link KidsTimeUpLock#isMileMarkerGateDue} so the cold-start restore agrees.
     */
    private boolean isMileMarkerLockDue() {
        return KidsTimeUpLock.isMileMarkerGateDue(getContext());
    }

    /**
     * KIDS: post the hard stop for the exact moment today's quota runs out.
     * Re-armed on every play/tickle because paused time is not counted.
     */
    private void scheduleForceStop() {
        Utils.removeCallbacks(mExpireTask);

        // Only while a clip is actually playing: paused/standby time isn't counted, so
        // there is no deadline to watch. No limit (timer = 0) = nothing can expire.
        if (!isActive() || mLastPlayStartMs == 0) {
            return;
        }

        if (!isForceStopActive()) {
            // A time-up gate unlock suspends the hard stop only until it lapses: wake up exactly
            // then (onTimerExpired re-checks everything and re-schedules), instead of waiting
            // for the next ~1 min tickle.
            long bypassMs = KidsTimeUpLock.getTimeUpBypassRemainingMs();

            if (bypassMs > 0 && mKidsData.isForceStopOnExpire()) {
                Utils.postDelayed(mExpireTask, bypassMs + 50);
            }

            return;
        }

        long remainingMs = getRemainingMs();

        if (remainingMs <= 0) {
            onTimerExpired();
        } else {
            Utils.postDelayed(mExpireTask, remainingMs);
            Log.d(TAG, "Hard stop scheduled in %s ms", remainingMs);
        }
    }

    private void cancelForceStop() {
        Utils.removeCallbacks(mExpireTask);
    }

    private void onTimerExpired() {
        if (!isActive()) {
            return;
        }

        if (!isForceStopActive()) { // suspended or disabled meanwhile: re-plan instead of stopping
            scheduleForceStop();
            return;
        }

        // Flush the played delta but KEEP counting: stopCounting() would drop the marker
        // and let the child watch on for free if the check below says "not expired yet".
        accumulatePlayTime();

        if (!isTimeExpired()) { // rounding / parent bonus added meanwhile
            scheduleForceStop();
            return;
        }

        forceStopSession();
    }

    /**
     * KIDS force stop: end the session NOW and stay covered behind the PIN gate — no return to
     * the playlist, no next video. KIDS v1.16: also the entry for an exhausted clip that was
     * allowed to finish (force stop OFF + car/night due): the player has already ended or is about
     * to be refused, so silencing it is a no-op and {@code stopCounting()} writes the pause anchor
     * (the cut, with force stop ON, is that stop).
     */
    private void forceStopSession() {
        cancelForceStop();

        final PlaybackPresenter presenter = PlaybackPresenter.instance(getContext());

        if (KidsTimeUpLock.isLocked()) {
            // Already cut and locked (e.g. another video was requested): keep the player down
            if (getPlayer() != null && getPlayer().isEngineInitialized()) {
                getPlayer().setPlayWhenReady(false);
            }
            presenter.forceFinish();
            return;
        }

        stopCounting();
        mIsCalmExitInProgress = true; // the calm-exit path must not fade a second time

        // Arm the gate BEFORE the transition: a video that finishes loading during the
        // ~2s fade (queued auto-next) must not clear the screen behind our back.
        KidsTimeUpLock.armState();

        showTimeUpMessage();

        // Silence + freeze the picture before the fade, otherwise the clip keeps
        // playing (audible) for the ~2s of the transition.
        if (getPlayer() != null && getPlayer().isEngineInitialized()) {
            getPlayer().setPlayWhenReady(false);
        }

        final Activity activity = getActivity();

        // KIDS force stop: cut the clip NOW, arm the screen immediately, and firmly finish the player
        // KIDS v1.9.8: always arm, activity or not. arm() null-checks the cover itself, and skipping
        // it left sQuotaGate false — the gate then could neither open by itself at the reset nor be
        // escaped with one key press (an activity-less arm can happen when the ticker fires while no
        // view is attached; applyOnResume schedules the one-shot on the next resume).
        // KIDS v1.10: inside the bedtime window the night scene takes the time-up slot; the gate
        // itself (mash, PIN, reset) is identical either way.
        armTimeUpGate(activity);
        presenter.forceFinish();
    }

    /** The scene choice shared by the hard stop and the leave-player hook: night inside the bedtime window, else car/black. */
    private void armTimeUpGate(Activity activity) {
        if (isBedtimeLockDue()) {
            KidsTimeUpLock.armNight(activity);
        } else {
            KidsTimeUpLock.arm(activity, mKidsData.isUseMileMarker());
        }
    }

    /**
     * KIDS v1.7.5: the "Lock at end" playback mode — the clip ended, so go black behind the
     * PIN gate and end the playback session.
     *
     * Same shape as {@link #forceStopSession()} minus the timer-specific bits: no time-up
     * message (the quota did not expire) and nothing to silence (the clip already ended).
     * KIDS v1.11: at bedtime the art is the night scene while the gate stays lock-at-end —
     * art only, no reset auto-open. KIDS v1.16: with an exhausted quota and Mile Marker on
     * (not bedtime) the art is the car — art only too (`sQuotaGate` false, no BACK-at-arrival
     * release, no rollover).
     * The gate is armed BEFORE the fade so a queued next clip cannot clear the screen
     * behind our back, and the overlay survives the player activity
     * ({@code KidsTimeUpLock.applyOnResume} in MotherActivity), exactly like the hard stop.
     * Unlocking needs the Kids Mode PIN after the usual 10 escape presses — or no PIN when
     * "Ask for the PIN after 10 presses" is off (v1.16).
     */
    private void lockScreenAtVideoEnd() {
        cancelForceStop();
        stopCounting();

        final PlaybackPresenter presenter = PlaybackPresenter.instance(getContext());

        KidsTimeUpLock.armState();

        final Activity activity = getActivity();
        // Decided once: the 2 s fade must not let a clock crossing change the art the log reports.
        final boolean nightArt = isBedtimeLockDue();
        // KIDS v1.16: stopCounting() above already wrote the pause anchor of an exhausted quota,
        // which is what MileMarkerOverlay derives its progress from (getWindowStartMs()).
        final boolean carArt = !nightArt && mKidsData.isUseMileMarker() && isTimeExpired();

        Runnable lockAndFinish = () -> {
            // KIDS v1.11: inside the bedtime window the end-of-clip lock uses the same art as the
            // quota gate (the cat, then the switched-off screen), but armed as ART ONLY: this lock
            // is not quota-driven, so it keeps the v1.7.5 semantics — no automatic opening at the
            // reset boundary and no BACK release. The PIN follows the mash switch (v1.16).
            if (nightArt) {
                KidsTimeUpLock.armNightArt(activity);
            } else if (carArt) {
                KidsTimeUpLock.armMileMarkerArt(activity);
            } else {
                KidsTimeUpLock.arm(activity);
            }

            presenter.forceFinish();
        };

        if (activity != null) {
            KidsScreenHelper.fadeToBlack(activity, lockAndFinish);
        } else {
            lockAndFinish.run();
        }

        Log.d(TAG, "KIDS: end-of-video lock armed, screen stays covered behind the gate (art=%s)",
                nightArt ? "SCENE_NIGHT" : carArt ? "SCENE_MILE_MARKER" : "SCENE_PLAIN");
    }

    /**
     * True when the current window's watch limit (plus any parent bonus) is reached.
     *
     * KIDS v1.9.7: an exhausted quota starts the pause; it is released only when the pause has
     * run its full interval (see {@link #resetWindowIfNeeded()}), never by elapsed time while
     * the quota is still unspent. The stored anchor counts as the pause boundary only when
     * {@link KidsModeData#isInCooldown()} says it was written at exhaustion; otherwise
     * {@code anchorCooldownIfNeeded()} below anchors a fresh pause instead of expiring on an
     * unrelated, older instant (a parent-lowered timer, or a crash between the counter and the
     * anchor save).
     *
     * KIDS v1.10: the pause anchor is written when the exhausted playback STOPS (or at the cut
     * with force-stop ON), so asking this question during a running clip — as the warnings, the
     * gate and the playlist all do — never starts the pause mid-clip.
     */
    public boolean isTimeExpired() {
        if (!isActive()) {
            return false;
        }

        resetWindowIfNeeded();
        // KIDS v1.9.5: roll first (a finished pause must zero the counters), then anchor a
        // fresh exhaustion — order matters, otherwise the new anchor is immediately expired.
        anchorCooldownIfNeeded();
        return mKidsData.getUsedMs() >= getLimitMs();
    }

    private long getLimitMs() {
        return KidsQuotaWindow.limitMs(mKidsData.getTimerMinutes(), mKidsData.getBonusMs());
    }

    private long getRemainingMs() {
        return KidsQuotaWindow.remainingMs(getLimitMs(), mKidsData.getUsedMs());
    }

    /**
     * KIDS v1.8: play time already measured but not persisted yet, so the countdown badge can
     * tick every second instead of freezing until the next ~1 min tickle and then jumping.
     * Bounded by the same gap guard the counter uses, so a frozen process (TV standby) can never
     * inflate what the badge shows.
     *
     * @return 0 while nothing is playing.
     */
    public long getUnflushedPlayMs() {
        long now = System.currentTimeMillis();

        if (mLastPlayStartMs == 0) {
            return 0;
        }

        long start = Math.max(mLastPlayStartMs, getWindowStartMs());
        long delta = now - start;

        return delta > 0 && delta < MAX_REAL_PLAY_GAP_MS ? delta : 0;
    }

    private long getWindowStartMs() {
        // KIDS v1.9.5: the stored window start IS the anchor (cooldown start when the quota
        // ran out). No clock grid: counting never reaches back before the anchor.
        return mKidsData.getWindowStartMs();
    }

    private void stopCounting() {
        accumulatePlayTime();
        mLastPlayStartMs = 0; // KIDS FIX: never carry a stale marker across a pause/standby
        // KIDS v1.10: the reset pause starts when the child stops watching. With "Stop
        // immediately" OFF the exhausted clip is allowed to finish, and its play time must not
        // burn the pause — the anchor is written HERE, not when the quota was crossed.
        anchorCooldownIfNeeded();
    }

    private void accumulatePlayTime() {
        if (mLastPlayStartMs == 0 || !isActive()) {
            mLastPlayStartMs = 0;
            return;
        }

        long now = System.currentTimeMillis();

        // KIDS FIX: roll the window over first, then only count the part of the gap that falls
        // inside it. A session that crosses the boundary must not push the previous window's
        // minutes onto the fresh counter.
        resetWindowIfNeeded();
        long start = Math.max(mLastPlayStartMs, getWindowStartMs());
        long delta = now - start;
        mLastPlayStartMs = now; // keep counting if still playing

        if (delta > 0 && delta < MAX_REAL_PLAY_GAP_MS) {
            mKidsData.addUsedMs(delta);
            // KIDS v1.10: the counter only SPENDS the budget — it never anchors the reset pause.
            // With "Stop immediately" OFF the clip keeps playing while the quota is crossed, so
            // anchoring here would let the remaining play time burn the pause (see stopCounting).
        } else if (delta >= MAX_REAL_PLAY_GAP_MS) {
            Log.d(TAG, "Ignoring non-play gap of %s ms (standby/frozen process)", delta);
        }
    }

    /**
     * KIDS v1.8: roll the counters over when the cooldown pause has run out.
     *
     * KIDS v1.9.7: the reset interval is a pause that only starts when the watch limit is
     * reached, so nothing rolls over before exhaustion — {@link KidsQuotaWindow#isWindowExpired}
     * returns false while {@code used < limit}, and the child's budget simply keeps being spent
     * down across sessions. Once exhausted, the pause boundary is the anchor written at
     * exhaustion when {@code inCooldown} is set, or — KIDS v1.12 — the last watched instant
     * ({@code lastWatchMs}) when the flag is missing, so a restart after the pause elapsed rolls
     * over here immediately. The pause anchor itself is written when the exhausted
     * playback STOPS (with force-stop ON: at the cut instead) by
     * {@link #anchorCooldownIfNeeded()}, and the pause lasts exactly one interval from the
     * boundary; the anchor written here is {@code now}, i.e. the rollover, so the next window
     * starts when the pause ends.
     */
    private void resetWindowIfNeeded() {
        // KIDS v1.15: while a gate is on screen IT owns the reset boundary — the car stays parked at
        // lamp 10 and the cat stays until the morning. A tickle must never drop the overlay by itself.
        if (KidsTimeUpLock.isLocked()) {
            return;
        }

        long now = System.currentTimeMillis();
        int intervalMinutes = mKidsData.getResetIntervalMinutes();

        if (!KidsQuotaWindow.isWindowExpired(mKidsData.getWindowStartMs(), now, intervalMinutes,
                mKidsData.getUsedMs(), getLimitMs(), mKidsData.isInCooldown(),
                mKidsData.getLastWatchMs())) {
            return;
        }

        // KIDS v1.10/v1.12: never mutate the window while the exhausted clip is still running
        // with force stop OFF — the fallback boundary could otherwise roll over mid-clip.
        if (mLastPlayStartMs != 0 && !isForceStopActive()) {
            return;
        }

        mKidsData.resetWindow(now);
        resetWarnings();
        // KIDS: a fresh window means a fresh quota — never keep the child locked past the reset
        KidsTimeUpLock.releaseStateOnly();
    }

    /**
     * KIDS v1.9.5: at the moment the quota becomes exhausted, re-anchor the reset window to
     * now, so the pause is exactly one interval measured from exhaustion. Anchored ONCE per
     * exhaustion (mInCooldown): without the flag every tickle would push the deadline out.
     * The flag is cleared on the way back out of exhaustion (below), so a parent extend
     * (setBonusMs) or a longer timer re-arms the anchor for the NEXT crossing — otherwise a
     * replenished quota would exhaust again against the stale first anchor and the pause
     * would end at the old deadline instead of one fresh interval from the new expiry.
     * resetWindow (natural rollover) clears the flag too, covering the idle case.
     *
     * KIDS v1.10: WHEN the anchor is written. It is the moment the exhausted playback STOPS:
     * {@code stopCounting()} (pause, end of clip, released engine) writes it after clearing the
     * play marker, and the idle {@code onTickle()} path writes it for an exhaustion nothing is
     * playing anymore (e.g. after a process restart). With "Stop immediately when time is up"
     * ON the cut is the stop, so the immediate anchor of v1.9.7 is kept by the mid-play guard
     * below. With it OFF the running clip is ALLOWED to finish: anchoring at the instant the
     * counter crossed the limit let the rest of that clip burn the reset pause and roll the
     * quota over mid-clip (the v1.10 bug). The counter ({@code accumulatePlayTime}) therefore
     * only spends the budget and never anchors.
     *
     * KIDS v1.9.7: the PAUSE anchor is written only here — never at rollover-of-elapsed-time,
     * since no pause exists until the limit is reached. KidsModeData.resetWindow() stores a
     * timestamp at rollover too, but without the {@code inCooldown} flag {@link
     * KidsQuotaWindow#isWindowExpired} never treats it as a boundary. Before exhaustion a stored
     * anchor carries no meaning and is ignored there (used < limit ⇒ no
     * rollover), which is what makes the budget spendable across sessions. The flag is what
     * turns the window start into a pause boundary; without it — a parent lowering the timer
     * below the already-counted usedMs, a crash between addUsedMs and the anchor save, or
     * {@code onPlay} clearing it — the KIDS v1.12 last watched instant is the fallback boundary
     * when known, and this method anchors at that instant instead of at {@code now}; without it
     * the window start is the only evidence left, and only a 0 boundary anchors a fresh pause.
     *
     * The flag is cleared in two places: at the source, by
     * {@code KidsModeData.applyParentTimeChange(...)}, which both setters call (a replenish while
     * the pause runs clears it; a grant after the pause already ran out performs the full rollover
     * there and keeps only that grant), so a fresh bonus spent in one gap cannot roll over
     * against the previous exhaustion's anchor; and by the used < limit branch below, which
     * covers every other way the quota can come back unspent (resetWindow clears it too).
     */
    private void anchorCooldownIfNeeded() {
        if (mKidsData == null) {
            return;
        }

        long limitMs = getLimitMs();

        if (limitMs <= 0 || mKidsData.getUsedMs() < limitMs) {
            if (mKidsData.isInCooldown()) {
                mKidsData.clearCooldown(); // quota replenished (extend/bonus/bigger timer):
                                           // a future exhaustion must anchor afresh
            }
            return;
        }

        // KIDS v1.10: with "Stop immediately" OFF the running clip is allowed to finish; its
        // play time must not burn the reset pause. Anchor when playback stops (stopCounting).
        if (mLastPlayStartMs != 0 && !isForceStopActive()) {
            return;
        }

        if (!mKidsData.isInCooldown()) {
            // KIDS v1.12: with the last watched instant known, the pause boundary is that
            // instant — a restart hours after the child stopped watching must not hand them a
            // fresh interval from the restart. The crossing would be wrong: with force stop OFF
            // the clip may run for hours past the limit, and crediting that overrun as pause
            // would open the gate too early. The boundary is clamped to the window start so it
            // never precedes the window it belongs to. An unknown boundary (older blob) keeps
            // today's behaviour: anchor at now.
            long lastWatchMs = mKidsData.getLastWatchMs();
            // Unknown watch instant (legacy blob): the window start is NOT evidence of when the
            // child stopped, and anchoring there would expire the pause immediately. Only real
            // evidence is clamped to the window start; without it the pause starts now.
            long boundary = lastWatchMs > 0
                    ? Math.max(lastWatchMs, mKidsData.getWindowStartMs())
                    : System.currentTimeMillis();
            mKidsData.anchorCooldown(boundary);
        }
    }

    private void checkWarnings() {
        if (!mKidsData.isCalmExit()) {
            return;
        }

        long remainingMs = getRemainingMs();

        if (remainingMs > 5 * 60_000L) {
            // KIDS v1.10: a replenished quota (e.g. the parent raised the timer) re-arms the
            // once-per-window warnings. Do NOT reset on used < limit: that is true through the
            // whole last-5-minutes phase and would repeat the 5-min banner on every tickle.
            resetWarnings();
        }

        if (remainingMs > 0 && remainingMs <= 60_000L && !mWarned1) {
            mWarned1 = true;
            showTimeLeftMessage(1);
        } else if (remainingMs > 60_000L && remainingMs <= 2 * 60_000L && !mWarned2) {
            mWarned2 = true;
            showTimeLeftMessage(2);
        } else if (remainingMs > 2 * 60_000L && remainingMs <= 5 * 60_000L && !mWarned5) {
            mWarned5 = true;
            showTimeLeftMessage(5);
        } else if (remainingMs == 0) {
            showTimeUpMessage();
        }
    }

    private void showTimeLeftMessage(int minutes) {
        if (getContext() == null) {
            return;
        }

        // KIDS v1.10: a toast was invisible in the player, and showing the player overlay on
        // every warning interrupted the clip. The banner is decoration: playback is untouched.
        CharSequence text = getContext().getString(R.string.kids_time_left, String.valueOf(minutes));
        Activity activity = getActivity();

        if (activity != null) {
            KidsWarningBanner.show(activity, text);
        } else {
            MessageHelpers.showMessage(getContext(), text.toString());
        }

        if (getPlayer() != null && getPlayer().isEngineInitialized() && getPlayer().isPlaying()) {
            KidsWarningBanner.playBeep();
        }

        Log.d(TAG, "Calm exit warning: %s minutes left", minutes);
    }

    private void showTimeUpMessage() {
        if (getContext() == null) {
            return;
        }

        // KIDS v1.10: one message per window — the exhausted clip keeps playing with force-stop
        // OFF, so checkWarnings reaches this again on every tickle until the playback stops.
        if (mTimeUpShown) {
            return;
        }

        mTimeUpShown = true;

        MessageHelpers.showMessage(getContext(), R.string.kids_time_up);

        if (getPlayer() != null && getPlayer().isEngineInitialized()) {
            getPlayer().setTitle(getContext().getString(R.string.kids_time_up));
            getPlayer().showOverlay(true);
        }
    }

    private void resetWarnings() {
        mWarned5 = false;
        mWarned2 = false;
        mWarned1 = false;
        mTimeUpShown = false;
    }

    /**
     * Reset warning flags after parent extends the session.
     */
    public void onSessionExtended() {
        resetWarnings();
        // KIDS: the parent granted more time — drop the time-up gate and its overlay
        KidsTimeUpLock.releaseStateOnly();
        scheduleForceStop();
    }
}
