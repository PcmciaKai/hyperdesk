package dev.hyperdesk.shell;

import android.hardware.HardwareBuffer;
import android.view.Surface;
import dev.hyperdesk.shell.ITouchCallback;

interface IShellService {
    // Reserved by Shizuku to stop the UserService cleanly when unbinding or on version change.
    void destroy() = 16777114;

    String request(String line) = 1;
    HardwareBuffer snapshot(int taskId) = 2;
    oneway void pointer(int kind, int a, int b) = 3;
    int createDisplay(in Surface surface, int width, int height, int dpi) = 4;
    boolean startTouch(ITouchCallback callback) = 5;
    void stopTouch() = 6;
}
