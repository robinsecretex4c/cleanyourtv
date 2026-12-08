package com.gathin.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Sets the Compagnon alarm again after a reboot, and at 8:30 on weekdays turns the screen off until 16:30
 * (NightActivity "off" mode), but only when the home screen or the night screen is in front: never over an app.
 */
public class NightReceiver extends BroadcastReceiver {
    static final String ACTION_DAY_OFF = "com.gathin.tvhome.action.DAY_OFF";

    @Override
    public void onReceive(Context c, Intent i) {
        if (ACTION_DAY_OFF.equals(i.getAction())) {
            if (MainActivity.homeInFront || NightActivity.inFront) NightActivity.startOff(c);
        }
        NightAlarm.schedule(c);
    }
}
