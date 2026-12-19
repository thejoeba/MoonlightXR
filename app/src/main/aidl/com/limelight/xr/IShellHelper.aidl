package com.limelight.xr;

import com.limelight.xr.ITouchpadListener;

// Runs as the shell user via Shizuku: task control MoonlightXR can't do as an app.
interface IShellHelper {
    // Shizuku calls this transaction code when it unbinds the service.
    void destroy() = 16777114;

    // Waits until pkg's task has settled (splash screens relaunch), then starts hostComponent
    // into that task with the extra hosted_app=pkg. Returns a log line; starts with "ok" on success.
    String hostIn(String pkg, String hostComponent) = 1;

    // If taskId is the top task and something else covers hostComponent, brings it back to the front.
    String rehost(int taskId, String hostComponent) = 2;

    // Adds an accessibility service to the enabled list, keeping the others.
    String enableAccessibility(String component) = 3;

    // Reads the puck's touchpad (the shell user may read /dev/input) and reports two-finger
    // gestures to listener until stopTouchpad or the listener dies. Returns a log line.
    String watchTouchpad(ITouchpadListener listener) = 4;

    void stopTouchpad() = 5;

    // Whether pkg already has a running task, so it can be attached to without its launcher.
    boolean hasTask(String pkg) = 6;
}
