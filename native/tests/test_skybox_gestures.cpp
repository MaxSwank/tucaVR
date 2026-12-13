#include "skybox_gestures.h"

#include <cassert>
#include <cmath>
#include <iostream>

using namespace vrplayer;

static bool ApproxEq(float a, float b, float eps = 1e-4f) {
    return std::fabs(a - b) <= eps;
}

static void TestTriggerSingleAndDoubleClick() {
    TriggerScreenGestureState st{};

    // Quick tap (press 50ms then release) -> arms pending single click, fires after 0.35s window.
    auto r = UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(!r.singleClick && !r.doubleClick && !r.dragStarted);
    r = UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.05f);
    assert(!r.dragStarted);
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(!r.singleClick && !r.doubleClick && !r.dragEnded);

    // Still inside double-click window -> no singleClick yet.
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.20f);
    assert(!r.singleClick);
    // Past double-click window -> singleClick fires!
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.20f);
    assert(r.singleClick && !r.doubleClick);

    // Double click: press+release, then press within 0.20s -> immediate doubleClick, no singleClick on release.
    UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.05f);
    UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.15f);
    r = UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(r.doubleClick && !r.singleClick);
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(!r.singleClick && !r.doubleClick);
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.50f);
    assert(!r.singleClick);
}

static void TestTriggerHoldAndMoveDrag() {
    TriggerScreenGestureState st{};

    // Hold >= kTriggerDragHoldSeconds starts drag.
    UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    auto r = UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.25f);
    assert(r.dragStarted && r.dragging && !r.singleClick);

    r = UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(!r.dragStarted && r.dragging);

    // Release ends drag and does NOT arm singleClick.
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    assert(r.dragEnded && !r.dragging && !r.singleClick);
    r = UpdateTriggerScreenGesture(st, false, true, true, 0.0f, 0.0f, -1.0f, 0.50f);
    assert(!r.singleClick);

    // Moving ray > 2 deg starts drag immediately even before hold timer expires.
    UpdateTriggerScreenGesture(st, true, true, true, 0.0f, 0.0f, -1.0f, 0.016f);
    // ~5 degrees deflection: sin(5 deg) ~ 0.087, cos(5 deg) ~ 0.996 < 0.9994
    r = UpdateTriggerScreenGesture(st, true, true, true, 0.087f, 0.0f, -0.996f, 0.016f);
    assert(r.dragStarted && r.dragging);
}

static void TestButtonLongPressReset() {
    ButtonLongPressState st{};

    // Short press (< 0.6s) fires shortPress on release.
    auto r = UpdateButtonLongPress(st, true, 0.20f);
    assert(!r.shortPress && !r.longPress);
    r = UpdateButtonLongPress(st, false, 0.016f);
    assert(r.shortPress && !r.longPress);

    // Long press (>= 0.6s) fires longPress once, no shortPress on release.
    r = UpdateButtonLongPress(st, true, 0.30f);
    assert(!r.longPress);
    r = UpdateButtonLongPress(st, true, 0.35f);
    assert(r.longPress && !r.shortPress);
    r = UpdateButtonLongPress(st, true, 0.30f);
    assert(!r.longPress);
    r = UpdateButtonLongPress(st, false, 0.016f);
    assert(!r.shortPress && !r.longPress);
}

static void TestThumbstickControlsBothHands() {
    ThumbstickActionState st{};
    ThumbstickInput in{};
    in.hasActiveMedia = true;

    // Right thumbstick right -> initial quick Seek +10s
    in.rightX = 0.9f;
    auto r = ResolveThumbstickActions(in, st, 0.016f);
    assert(ApproxEq(r.seekDeltaSeconds, kSeekJumpSeconds));
    assert(!r.isScrubbing && !r.scrubStarted);
    assert(r.trackSkipDelta == 0 && ApproxEq(r.zoomWidthDelta, 0.0f));

    // Holding < 2.0s does NOT start scrubbing or spam repeated jumps
    r = ResolveThumbstickActions(in, st, 1.50f);
    assert(ApproxEq(r.seekDeltaSeconds, 0.0f) && !r.isScrubbing && !r.scrubStarted);

    // Reaching 2.0s hold enters continuous forward scrub mode
    r = ResolveThumbstickActions(in, st, 0.55f);
    assert(r.scrubStarted && r.isScrubbing && r.scrubDeltaSeconds > 0.0f);

    // Continuing to hold keeps scrubbing at step intervals
    r = ResolveThumbstickActions(in, st, 0.25f);
    assert(!r.scrubStarted && r.isScrubbing && r.scrubDeltaSeconds > 0.0f);

    // Releasing thumbstick immediately stops scrubbing
    in.rightX = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.016f);
    assert(r.scrubEnded && !r.isScrubbing && ApproxEq(r.scrubDeltaSeconds, 0.0f));

    // Holding left for >= 2.0s scrubs backward
    in.leftX = -1.0f;
    r = ResolveThumbstickActions(in, st, 0.016f);
    assert(ApproxEq(r.seekDeltaSeconds, -kSeekJumpSeconds));
    r = ResolveThumbstickActions(in, st, 1.90f);
    assert(!r.isScrubbing);
    r = ResolveThumbstickActions(in, st, 0.20f);
    assert(r.scrubStarted && r.isScrubbing && r.scrubDeltaSeconds < 0.0f);
    in.leftX = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.016f);
    assert(r.scrubEnded && !r.isScrubbing);

    // Left thumbstick up (no grip) -> Zoom in
    in = {};
    in.hasActiveMedia = true;
    in.leftY = 1.0f;
    r = ResolveThumbstickActions(in, st, 0.5f);
    assert(r.zoomWidthDelta > 0.0f && !r.zoomEnded && ApproxEq(r.volumeDelta, 0.0f));

    // Release zoom stick -> zoomEnded fires so transform persists
    in.leftY = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.016f);
    assert(r.zoomEnded);

    // Grip (alone) + Stick Right -> Instant Next Track (+1), even when isScreenGrabbed is true
    in = {};
    in.hasActiveMedia = true;
    in.rightGripHeld = true;
    in.isScreenGrabbed = true;
    in.rightX = 0.85f;
    r = ResolveThumbstickActions(in, st, 0.016f);
    assert(r.trackSkipDelta == 1 && r.speedStepDelta == 0 && ApproxEq(r.seekDeltaSeconds, 0.0f));

    // Grip + Trigger together + Double-Tap Stick Right (within 0.35s) -> Speed Step Faster (+1), no track skip
    in = {};
    in.hasActiveMedia = true;
    in.rightGripHeld = true;
    in.rightTriggerHeld = true;
    in.rightX = 0.9f;
    r = ResolveThumbstickActions(in, st, 0.70f); // first tap
    assert(r.speedStepDelta == 0 && r.trackSkipDelta == 0);
    in.rightX = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.08f); // release stick
    assert(r.speedStepDelta == 0 && r.trackSkipDelta == 0);
    in.rightX = 0.9f;
    r = ResolveThumbstickActions(in, st, 0.08f); // second tap -> speed +1!
    assert(r.speedStepDelta == 1 && r.trackSkipDelta == 0);
    in.rightX = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.40f);
    assert(r.trackSkipDelta == 0 && r.speedStepDelta == 0);

    // Grip + Trigger together + Double-Tap Stick Left (within 0.35s) -> Speed Step Slower (-1)
    in = {};
    in.hasActiveMedia = true;
    in.leftGripHeld = true;
    in.leftTriggerHeld = true;
    in.rightX = -0.9f;
    r = ResolveThumbstickActions(in, st, 0.05f);
    assert(r.speedStepDelta == 0);
    in.rightX = 0.0f;
    r = ResolveThumbstickActions(in, st, 0.08f);
    in.rightX = -0.9f;
    r = ResolveThumbstickActions(in, st, 0.08f);
    assert(r.speedStepDelta == -1 && r.trackSkipDelta == 0);

    // Secondary (cross-hand) Trigger alone + Stick Left -> Instant Previous Track (-1) after cooldown
    in = {};
    in.hasActiveMedia = true;
    in.secondaryTriggerHeld = true;
    in.rightX = -0.9f;
    r = ResolveThumbstickActions(in, st, 0.70f);
    assert(r.trackSkipDelta == -1 && r.speedStepDelta == 0 && ApproxEq(r.seekDeltaSeconds, 0.0f));

    // Left Grip + Left Stick Down -> Volume Down
    in = {};
    in.hasActiveMedia = true;
    in.leftGripHeld = true;
    in.leftY = -1.0f;
    r = ResolveThumbstickActions(in, st, 0.5f);
    assert(r.volumeDelta < 0.0f && ApproxEq(r.zoomWidthDelta, 0.0f));

    // Sphere mode (180/360) without Grip: Stick Up -> Sphere Zoom In (not volume)
    in = {};
    in.hasActiveMedia = true;
    in.isSphereMode = true;
    in.rightY = 1.0f;
    r = ResolveThumbstickActions(in, st, 0.5f);
    assert(r.sphereZoomDelta > 0.0f && ApproxEq(r.volumeDelta, 0.0f) && ApproxEq(r.zoomWidthDelta, 0.0f));

    // Sphere mode with Grip: Stick Up -> Volume Up
    in.rightGripHeld = true;
    r = ResolveThumbstickActions(in, st, 0.5f);
    assert(r.volumeDelta > 0.0f && ApproxEq(r.sphereZoomDelta, 0.0f));
}

static void TestTwoHandPinchZoom() {
    TwoHandPinchZoomState st{};

    // Start pinching with 0.30m span at 2.8m screen width
    auto r = UpdateTwoHandPinchZoom(st, true, true, 0.30f, 2.8f);
    assert(r.active && ApproxEq(r.newBoundWidth, 2.8f));

    // Move hands to 0.60m (2x) -> width doubles to 5.6m
    r = UpdateTwoHandPinchZoom(st, true, true, 0.60f, 2.8f);
    assert(r.active && ApproxEq(r.newBoundWidth, 5.6f));

    // Move hands very far -> clamps to kMaxScreenBoundWidth (8.0m)
    r = UpdateTwoHandPinchZoom(st, true, true, 1.50f, 5.6f);
    assert(r.active && ApproxEq(r.newBoundWidth, kMaxScreenBoundWidth));

    // Release -> ended fires
    r = UpdateTwoHandPinchZoom(st, false, true, 1.50f, 8.0f);
    assert(!r.active && r.ended);
}

static void TestSphereDragAndZoomMath() {
    // Dragging ray from straight ahead (0, 0, -1) to the right (+0.5, 0, -0.866) -> negative yaw delta (rotates -Z right)
    auto d = ComputeSphereDragDelta(0.0f, 0.0f, -1.0f, 0.5f, 0.0f, -0.8660254f);
    assert(d.deltaYawRad < -0.5f && ApproxEq(d.deltaPitchRad, 0.0f));

    // Dragging ray upward (0, +0.5, -0.866) -> positive pitch delta (rotates -Z upward)
    d = ComputeSphereDragDelta(0.0f, 0.0f, -1.0f, 0.0f, 0.5f, -0.8660254f);
    assert(ApproxEq(d.deltaYawRad, 0.0f) && d.deltaPitchRad > 0.5f);

    // Sphere zoom shift: zoom=1.0 -> 0m; zoom=2.0 on R=20m -> +10m; zoom=0.5 -> clamped to 0.6 -> negative shift
    assert(ApproxEq(ComputeSphereZoomForwardShift(20.0f, 1.0f), 0.0f));
    assert(ApproxEq(ComputeSphereZoomForwardShift(20.0f, 2.0f), 10.0f));
    assert(ComputeSphereZoomForwardShift(20.0f, 0.6f) < 0.0f);
}

int main() {
    TestTriggerSingleAndDoubleClick();
    TestTriggerHoldAndMoveDrag();
    TestButtonLongPressReset();
    TestThumbstickControlsBothHands();
    TestTwoHandPinchZoom();
    TestSphereDragAndZoomMath();
    std::cout << "All Skybox gesture tests passed!" << std::endl;
    return 0;
}
