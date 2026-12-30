package dev.hyperdesk.shell;

oneway interface ITouchCallback {
    void onTouchFrame(long uptimeMs, in int[] ids, in float[] xs, in float[] ys);
}
