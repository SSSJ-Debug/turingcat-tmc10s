package com.tlm.desk;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 被原版桌面清掉后，靠闹钟把自己拉回来 */
public class ReviveReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            c.startService(new Intent(c, DeskService.class));
        } catch (Throwable t) {
        }
    }
}
