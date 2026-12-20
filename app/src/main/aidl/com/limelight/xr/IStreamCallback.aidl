package com.limelight.xr;

oneway interface IStreamCallback {
    void onStage(String stage);
    void onStarted();
    void onTerminated(int errorCode, String message);
    void onMessage(String message);
    // MoonBridge.CONN_STATUS_OKAY or CONN_STATUS_POOR, as the connection reports it
    void onConnectionStatus(int status);
}
