#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>

namespace vrplayer {

// Skybox VR-inspired input timing and sensitivity constants.
constexpr float kTriggerDragHoldSeconds = 0.22f;
constexpr float kTriggerDragAngleCos = 0.9994f; // ~2.0 degrees of angular deflection
constexpr float kDoubleClickWindowSeconds = 0.35f;
constexpr float kLongPressResetSeconds = 0.60f;
constexpr float kThumbstickDeadzone = 0.20f;
constexpr float kSeekJumpSeconds = 10.0f;
constexpr float kSeekRepeatSeconds = 0.45f;
constexpr float kScrubHoldThresholdSeconds = 2.0f;
constexpr float kScrubStepIntervalSeconds = 0.18f;
constexpr float kScrubMaxSpeedSecPerSec = 18.0f;
constexpr float kTrackSkipRepeatSeconds = 0.65f;
constexpr float kSkipDoubleTapWindowSeconds = 0.35f;
constexpr float kZoomSpeedMetersPerSec = 1.6f;
constexpr float kSphereZoomSpeedPerSec = 0.9f;
constexpr float kMinSphereZoom = 0.6f;
constexpr float kDefaultSphereZoom = kMinSphereZoom;
constexpr float kMaxSphereZoom = 2.5f;
constexpr float kMaxSpherePitchRad = 1.22173048f; // 70 degrees
constexpr float kVolumeSpeedPerSec = 0.6f;
constexpr float kMinScreenBoundWidth = 0.8f;
constexpr float kMaxScreenBoundWidth = 8.0f;
constexpr float kTwoHandMinSpanMeters = 0.06f;

struct TriggerGestureResult {
    bool singleClick = false; // Toggle control panel visibility
    bool doubleClick = false; // Toggle Play / Pause
    bool dragStarted = false; // Entered screen drag mode via trigger/pinch hold
    bool dragging = false;    // Currently dragging screen via trigger/pinch
    bool dragEnded = false;   // Released screen after trigger/pinch drag
};

// State machine for Skybox VR's 3-in-1 trigger / open-space pinch gesture:
// - Single quick tap: toggle control panel
// - Double quick tap: play / pause
// - Hold (> 220ms) or move (> 2 deg) while aiming at a flat/curved screen: drag screen
struct TriggerScreenGestureState {
    bool prevPressed = false;
    bool pressActive = false;
    bool pressCanDrag = false;
    bool dragging = false;
    bool suppressNextRelease = false;
    float holdTime = 0.0f;
    bool pendingSingleClick = false;
    float pendingClickTimer = 0.0f;
    float pressStartDirX = 0.0f;
    float pressStartDirY = 0.0f;
    float pressStartDirZ = -1.0f;

    void Cancel() {
        prevPressed = false;
        pressActive = false;
        pressCanDrag = false;
        dragging = false;
        suppressNextRelease = false;
        holdTime = 0.0f;
        pendingSingleClick = false;
        pendingClickTimer = 0.0f;
    }
};

inline TriggerGestureResult UpdateTriggerScreenGesture(TriggerScreenGestureState &state, bool currPressed,
                                                       bool canInteract, bool canDragScreen, float rayDirX,
                                                       float rayDirY, float rayDirZ, float dt) {
    TriggerGestureResult out{};
    const float safeDt = (dt > 0.0f) ? dt : 0.0f;

    // Resolve an expired pending single-click even if the user moved away.
    if (state.pendingSingleClick) {
        state.pendingClickTimer += safeDt;
        if (state.pendingClickTimer >= kDoubleClickWindowSeconds) {
            state.pendingSingleClick = false;
            state.pendingClickTimer = 0.0f;
            out.singleClick = true;
        }
    }

    if (!canInteract) {
        if (state.dragging) {
            state.dragging = false;
            out.dragEnded = true;
        }
        state.pressActive = false;
        state.pressCanDrag = false;
        state.suppressNextRelease = false;
        state.holdTime = 0.0f;
        state.prevPressed = currPressed;
        return out;
    }

    const bool justPressed = currPressed && !state.prevPressed;
    const bool justReleased = !currPressed && state.prevPressed;

    if (justPressed) {
        if (state.pendingSingleClick) {
            // Second tap within the double-click window -> immediate Play / Pause.
            state.pendingSingleClick = false;
            state.pendingClickTimer = 0.0f;
            state.suppressNextRelease = true;
            state.pressActive = false;
            state.pressCanDrag = false;
            state.dragging = false;
            state.holdTime = 0.0f;
            out.doubleClick = true;
        } else {
            state.pressActive = true;
            state.pressCanDrag = canDragScreen;
            state.dragging = false;
            state.suppressNextRelease = false;
            state.holdTime = 0.0f;
            state.pressStartDirX = rayDirX;
            state.pressStartDirY = rayDirY;
            state.pressStartDirZ = rayDirZ;
        }
    } else if (currPressed && state.pressActive) {
        state.holdTime += safeDt;
        if (!state.dragging && state.pressCanDrag) {
            const float dot =
                rayDirX * state.pressStartDirX + rayDirY * state.pressStartDirY + rayDirZ * state.pressStartDirZ;
            if (state.holdTime >= kTriggerDragHoldSeconds || dot < kTriggerDragAngleCos) {
                state.dragging = true;
                out.dragStarted = true;
            }
        }
    } else if (justReleased) {
        if (state.suppressNextRelease) {
            state.suppressNextRelease = false;
        } else if (state.dragging) {
            state.dragging = false;
            out.dragEnded = true;
        } else if (state.pressActive) {
            // Quick tap released without dragging -> arm single-click (may upgrade to double-click).
            state.pendingSingleClick = true;
            state.pendingClickTimer = 0.0f;
        }
        state.pressActive = false;
        state.pressCanDrag = false;
        state.holdTime = 0.0f;
    }

    out.dragging = state.dragging;
    state.prevPressed = currPressed;
    return out;
}

struct ButtonLongPressResult {
    bool shortPress = false; // Fired on release if hold < threshold
    bool longPress = false;  // Fired once when hold reaches threshold
};

// State machine for B / Y button: short-press = back/toggle panels, long-press = reset view/screen.
struct ButtonLongPressState {
    bool prevPressed = false;
    bool longPressFired = false;
    float holdTime = 0.0f;

    void Reset() {
        prevPressed = false;
        longPressFired = false;
        holdTime = 0.0f;
    }
};

inline ButtonLongPressResult UpdateButtonLongPress(ButtonLongPressState &state, bool currPressed, float dt,
                                                   float holdThreshold = kLongPressResetSeconds) {
    ButtonLongPressResult out{};
    const float safeDt = (dt > 0.0f) ? dt : 0.0f;

    if (currPressed) {
        state.holdTime += safeDt;
        if (!state.longPressFired && state.holdTime >= holdThreshold) {
            state.longPressFired = true;
            out.longPress = true;
        }
    } else {
        if (state.prevPressed && !state.longPressFired) {
            out.shortPress = true;
        }
        state.holdTime = 0.0f;
        state.longPressFired = false;
    }

    state.prevPressed = currPressed;
    return out;
}

struct ThumbstickInput {
    float leftX = 0.0f;
    float leftY = 0.0f;
    float rightX = 0.0f;
    float rightY = 0.0f;
    bool leftGripHeld = false;
    bool rightGripHeld = false;
    bool leftTriggerHeld = false;
    bool rightTriggerHeld = false;
    bool secondaryTriggerHeld = false;
    bool leftScrollingPanel = false;
    bool rightScrollingPanel = false;
    bool isScreenGrabbed = false;
    bool isBrowserGrabbed = false;
    bool hasActiveMedia = false;
    bool photoActive = false;
    bool isSphereMode = false;
    float seekJumpSeconds = kSeekJumpSeconds;
};

struct ThumbstickActionState {
    float seekCooldown = 0.0f;
    float trackSkipCooldown = 0.0f;
    int prevSkipStickDir = 0;   // -1 = left, +1 = right, 0 = neutral while holding Secondary
    int pendingSkipDir = 0;     // Armed single-tap track skip awaiting possible double-tap
    float pendingSkipTimer = 0.0f;
    int horizontalHoldDir = 0;  // -1 = left, +1 = right, 0 = neutral
    float horizontalHoldTime = 0.0f;
    bool isScrubbing = false;
    float scrubStepCooldown = 0.0f;
    bool wasZooming = false;
};

struct ThumbstickActionResult {
    bool anyStickActive = false;
    float seekDeltaSeconds = 0.0f;  // Non-zero when a quick seek jump should fire (+10s / -10s)
    bool scrubStarted = false;      // True on the frame 2s hold enters continuous scrub mode
    bool isScrubbing = false;       // True while continuously scrubbing (held >= 2s)
    bool scrubEnded = false;        // True on the frame the stick is released from scrub mode
    float scrubDeltaSeconds = 0.0f; // Non-zero scrub step while isScrubbing (+ forward, - backward)
    int trackSkipDelta = 0;         // +1 = next track, -1 = previous track
    int speedStepDelta = 0;         // +1 = next faster speed, -1 = next slower speed (Secondary + double-tap L/R)
    float zoomWidthDelta = 0.0f;    // Delta in meters to apply to flat/curved screen bound width
    float sphereZoomDelta = 0.0f;   // Delta in zoom factor to apply to 180/360/fisheye sphere zoom
    bool zoomEnded = false;         // True when user releases zoom stick (persist transform)
    float volumeDelta = 0.0f;       // Delta in [0..1] volume units
};

inline float ApplyAxisDeadzone(float value, float deadzone = kThumbstickDeadzone) {
    return (std::fabs(value) < deadzone) ? 0.0f : value;
}

// Unified Skybox VR-style thumbstick resolver working identically on Left and Right controllers:
// - Stick Left / Right (no Grip): Seek -10s / +10s
// - Grip + Stick Left / Right: Previous / Next video
// - Stick Up / Down (no Grip): Zoom screen in / out (or Volume in 180/360 sphere mode)
// - Grip + Stick Up / Down: Volume up / down
inline ThumbstickActionResult ResolveThumbstickActions(const ThumbstickInput &in, ThumbstickActionState &state,
                                                       float dt) {
    ThumbstickActionResult out{};
    const float safeDt = (dt > 0.0f) ? dt : 0.0f;

    state.seekCooldown = std::max(0.0f, state.seekCooldown - safeDt);
    state.trackSkipCooldown = std::max(0.0f, state.trackSkipCooldown - safeDt);
    state.scrubStepCooldown = std::max(0.0f, state.scrubStepCooldown - safeDt);

    auto stopHorizontalHold = [&]() {
        if (state.isScrubbing) {
            state.isScrubbing = false;
            out.scrubEnded = true;
        }
        state.horizontalHoldDir = 0;
        state.horizontalHoldTime = 0.0f;
        state.scrubStepCooldown = 0.0f;
    };

    const float lx = in.leftScrollingPanel ? 0.0f : ApplyAxisDeadzone(in.leftX);
    const float ly = in.leftScrollingPanel ? 0.0f : ApplyAxisDeadzone(in.leftY);
    const float rx = in.rightScrollingPanel ? 0.0f : ApplyAxisDeadzone(in.rightX);
    const float ry = in.rightScrollingPanel ? 0.0f : ApplyAxisDeadzone(in.rightY);

    // Choose whichever stick has stronger deflection so both single-handed right and left work identically.
    const float leftMagSq = lx * lx + ly * ly;
    const float rightMagSq = rx * rx + ry * ry;
    const float ax = (rightMagSq >= leftMagSq) ? rx : lx;
    const float ay = (rightMagSq >= leftMagSq) ? ry : ly;

    const bool anyGrip = in.leftGripHeld || in.rightGripHeld;
    const bool anyTrigger = in.leftTriggerHeld || in.rightTriggerHeld;
    // Speed gesture requires BOTH Secondary (Grip) AND Trigger held simultaneously + double-tap L/R.
    const bool speedModifier = anyGrip && anyTrigger;
    const bool skipModifier = !speedModifier && (anyGrip || in.secondaryTriggerHeld);
    const bool screenActive = in.hasActiveMedia || in.photoActive;
    out.anyStickActive = (ax != 0.0f || ay != 0.0f);

    // Expire pending speed double-tap window if time runs out or modifier is released.
    if (state.pendingSkipDir != 0) {
        state.pendingSkipTimer += safeDt;
        if (!speedModifier || state.pendingSkipTimer >= kSkipDoubleTapWindowSeconds) {
            state.pendingSkipDir = 0;
            state.pendingSkipTimer = 0.0f;
        }
    }

    // Secondary (Grip) + Trigger + double-tap horizontal stick -> Step playback speed slower / faster.
    if (out.anyStickActive && speedModifier && std::fabs(ax) >= std::fabs(ay)) {
        stopHorizontalHold();
        if (state.wasZooming) {
            state.wasZooming = false;
            out.zoomEnded = true;
        }
        const int dir = (ax > 0.0f) ? 1 : -1;
        if (dir != state.prevSkipStickDir) {
            if (in.hasActiveMedia) {
                if (state.pendingSkipDir == dir && state.pendingSkipTimer < kSkipDoubleTapWindowSeconds) {
                    out.speedStepDelta = dir;
                    state.pendingSkipDir = 0;
                    state.pendingSkipTimer = 0.0f;
                } else {
                    state.pendingSkipDir = dir;
                    state.pendingSkipTimer = 0.0f;
                }
            }
        }
        state.prevSkipStickDir = dir;
        return out;
    }
    state.prevSkipStickDir = 0;

    // Secondary (Grip or cross-hand Trigger alone) + horizontal stick -> Instant Next / Previous video.
    if (out.anyStickActive && skipModifier && std::fabs(ax) >= std::fabs(ay)) {
        stopHorizontalHold();
        if (state.wasZooming) {
            state.wasZooming = false;
            out.zoomEnded = true;
        }
        if (in.hasActiveMedia && state.trackSkipCooldown <= 0.0f) {
            out.trackSkipDelta = (ax > 0.0f) ? 1 : -1;
            state.trackSkipCooldown = kTrackSkipRepeatSeconds;
        }
        return out;
    }

    // While actively grabbing/dragging a screen or browser, the drag handler owns the stick.
    if (in.isScreenGrabbed || in.isBrowserGrabbed) {
        stopHorizontalHold();
        if (state.wasZooming) {
            state.wasZooming = false;
            out.zoomEnded = true;
        }
        return out;
    }

    bool zoomingThisFrame = false;
    bool horizontalSeekHeldThisFrame = false;

    if (out.anyStickActive) {
        // Axis dominance prevents accidental diagonal seeks while zooming or zooms while seeking.
        const bool horizontalDominant = std::fabs(ax) >= std::fabs(ay);
        if (skipModifier) {
            if (!horizontalDominant && in.hasActiveMedia) {
                out.volumeDelta = ay * kVolumeSpeedPerSec * safeDt;
            }
        } else {
            if (horizontalDominant) {
                if (in.hasActiveMedia) {
                    horizontalSeekHeldThisFrame = true;
                    const int dir = (ax > 0.0f) ? 1 : -1;
                    if (state.horizontalHoldDir != dir) {
                        // Fresh horizontal push (or direction flip): fire quick +/-10s jump and start 2s hold timer.
                        if (state.isScrubbing) {
                            state.isScrubbing = false;
                            out.scrubEnded = true;
                        }
                        state.horizontalHoldDir = dir;
                        state.horizontalHoldTime = 0.0f;
                        state.scrubStepCooldown = 0.0f;
                        if (state.seekCooldown <= 0.0f) {
                            const float jumpSec = (in.seekJumpSeconds > 0.0f) ? in.seekJumpSeconds : kSeekJumpSeconds;
                            out.seekDeltaSeconds = (dir > 0) ? jumpSec : -jumpSec;
                            state.seekCooldown = kSeekRepeatSeconds;
                        }
                    } else {
                        // Same direction still held: wait 2.0s, then continuously scrub until released.
                        state.horizontalHoldTime += safeDt;
                        if (state.horizontalHoldTime >= kScrubHoldThresholdSeconds) {
                            if (!state.isScrubbing) {
                                state.isScrubbing = true;
                                out.scrubStarted = true;
                                state.scrubStepCooldown = 0.0f;
                            }
                            out.isScrubbing = true;
                            if (state.scrubStepCooldown <= 0.0f) {
                                out.scrubDeltaSeconds = ax * kScrubMaxSpeedSecPerSec * kScrubStepIntervalSeconds;
                                state.scrubStepCooldown = kScrubStepIntervalSeconds;
                            }
                        }
                    }
                }
            } else {
                if (screenActive && !in.isSphereMode) {
                    out.zoomWidthDelta = ay * kZoomSpeedMetersPerSec * safeDt;
                    zoomingThisFrame = true;
                } else if (screenActive && in.isSphereMode) {
                    out.sphereZoomDelta = ay * kSphereZoomSpeedPerSec * safeDt;
                    zoomingThisFrame = true;
                }
            }
        }
    }

    if (!horizontalSeekHeldThisFrame) {
        stopHorizontalHold();
    }

    if (state.wasZooming && !zoomingThisFrame) {
        out.zoomEnded = true;
    }
    state.wasZooming = zoomingThisFrame;

    return out;
}

struct TwoHandPinchZoomState {
    bool active = false;
    float initialSpan = 0.0f;
    float initialBoundWidth = 2.8f;

    void Reset() {
        active = false;
        initialSpan = 0.0f;
    }
};

struct TwoHandPinchZoomResult {
    bool active = false;
    bool ended = false;
    float newBoundWidth = 0.0f;
};

// Two-handed pinch-to-zoom for hand tracking: pinch with both hands outside UI panels
// and move hands apart/together to scale the virtual screen proportionally.
inline TwoHandPinchZoomResult UpdateTwoHandPinchZoom(TwoHandPinchZoomState &state, bool bothPinching, bool canZoom,
                                                     float currentSpanMeters, float currentBoundWidth) {
    TwoHandPinchZoomResult out{};
    if (!bothPinching || !canZoom) {
        if (state.active) {
            state.active = false;
            out.ended = true;
        }
        return out;
    }

    if (!state.active) {
        if (currentSpanMeters >= kTwoHandMinSpanMeters) {
            state.active = true;
            state.initialSpan = currentSpanMeters;
            state.initialBoundWidth = std::clamp(currentBoundWidth, kMinScreenBoundWidth, kMaxScreenBoundWidth);
            out.active = true;
            out.newBoundWidth = state.initialBoundWidth;
        }
        return out;
    }

    out.active = true;
    const float ratio = currentSpanMeters / std::max(state.initialSpan, kTwoHandMinSpanMeters);
    out.newBoundWidth = std::clamp(state.initialBoundWidth * ratio, kMinScreenBoundWidth, kMaxScreenBoundWidth);
    return out;
}

struct SphereDragDelta {
    float deltaYawRad = 0.0f;
    float deltaPitchRad = 0.0f;
};

// Computes 1:1 yaw and pitch rotation deltas (radians) from two normalized controller ray directions
// so holding trigger and moving the controller drags a 180/360/fisheye video smoothly with the hand.
inline SphereDragDelta ComputeSphereDragDelta(float prevDirX, float prevDirY, float prevDirZ, float currDirX,
                                              float currDirY, float currDirZ) {
    constexpr float kPi = 3.14159265358979323846f;
    constexpr float kTwoPi = 2.0f * kPi;

    const float prevYaw = std::atan2(-prevDirX, -prevDirZ);
    const float currYaw = std::atan2(-currDirX, -currDirZ);
    float dYaw = currYaw - prevYaw;
    while (dYaw > kPi) {
        dYaw -= kTwoPi;
    }
    while (dYaw < -kPi) {
        dYaw += kTwoPi;
    }

    const float prevPitch = std::asin(std::clamp(prevDirY, -1.0f, 1.0f));
    const float currPitch = std::asin(std::clamp(currDirY, -1.0f, 1.0f));
    const float dPitch = currPitch - prevPitch;

    return {dYaw, dPitch};
}

// Computes the sphere center shift along its forward axis (-Z) for a given zoom factor (> 1 zooms in, < 1 zooms out).
inline float ComputeSphereZoomForwardShift(float sphereRadius, float zoomFactor) {
    const float z = std::clamp(zoomFactor, kMinSphereZoom, kMaxSphereZoom);
    return sphereRadius * (1.0f - (1.0f / z));
}

} // namespace vrplayer
