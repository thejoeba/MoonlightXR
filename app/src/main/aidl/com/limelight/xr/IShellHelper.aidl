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

    // Adds an accessibility service to the enabled list, keeping the others. Already listed but
    // not running (an update unbinds it and the system doesn't bind it again), it's taken off
    // the list and put back, which binds it.
    String enableAccessibility(String component, boolean running) = 3;

    // Reads the puck's touchpad (the shell user may read /dev/input) and reports two-finger
    // gestures to listener until stopTouchpad or the listener dies. Returns a log line.
    String watchTouchpad(ITouchpadListener listener) = 4;

    void stopTouchpad() = 5;

    // Whether pkg already has a running task, so it can be attached to without its launcher.
    boolean hasTask(String pkg) = 6;

    // The activities in a task, top first, as flattened component names.
    List<String> taskActivities(int taskId) = 7;

    // Starts the host in a task straight away (the app's already settled there). Returns a log line.
    String hostAgain(int taskId, String pkg, String hostComponent) = 8;
}
