package app.amber.core.automation.display;

import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

interface IAmberDisplayService {
    int uid() = 1;
    Bundle capabilities() = 2;
    int createDisplay(String runId, String authorizedPackageName, long generation, int width, int height, int dpi, in Surface surface) = 3;
    int launchOnDisplay(long generation, int displayId, String packageName) = 4;
    boolean injectMotion(long generation, int displayId, String observedPackageName, in MotionEvent event) = 5;
    boolean injectKey(long generation, int displayId, String observedPackageName, in KeyEvent event) = 6;
    void release(long generation, String reason) = 7;
    int setMainDisplayPowerOff(long generation, boolean powerOff, IBinder callerToken) = 8;
    int setVirtualAudioMuted(long generation, boolean muted, IBinder callerToken) = 9;
    int pressBack(long generation, int displayId, String observedPackageName) = 10;
    void destroy() = 16777114;
}
