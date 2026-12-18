package com.limelight.xr;

oneway interface IStreamCallback {
    void onStage(String stage);
    void onStarted();
    void onTerminated(int errorCode, String message);
    void onMessage(String message);
}
