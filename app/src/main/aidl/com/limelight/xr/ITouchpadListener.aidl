package com.limelight.xr;

// Two-finger gestures on the puck's touchpad, reported by the shell helper.
interface ITouchpadListener {
    // Fingers moved while scrolling, in touchpad units (25 per mm); +y is toward you.
    oneway void onScroll(float dx, float dy);

    // A quick two-finger tap.
    oneway void onTwoFingerTap();

    // One finger: action 0 down, 1 moved by (dx, dy), 2 lifted; touchpad units, +y toward you.
    oneway void onOneFinger(int action, float dx, float dy);
}
