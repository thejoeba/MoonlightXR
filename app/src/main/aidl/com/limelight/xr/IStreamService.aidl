package com.limelight.xr;

import android.os.Bundle;
import android.view.Surface;
import com.limelight.xr.IStreamCallback;

// One host session per service process; moonlight-common-c allows one stream per process.
interface IStreamService {
    void start(in Surface surface, in Bundle args, IStreamCallback callback);
    void stop();

    oneway void mousePosition(int x, int y, int refWidth, int refHeight);
    oneway void mouseMove(int dx, int dy);
    oneway void mouseButton(boolean down, int button);
    oneway void scroll(int amount);
    oneway void hscroll(int amount);
    oneway void text(String text);
    oneway void key(int keyCode, int deviceId, boolean down, int modifiers);
}
