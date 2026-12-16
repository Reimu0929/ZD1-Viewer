package com.hakurei.zd1diag;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;

public class UsbReceiver extends BroadcastReceiver {
    private static final String TAG = "ZD1DIAG";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "null" : intent.getAction();
        UsbDevice device = null;
        if (intent != null) {
            try {
                device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            } catch (Exception ignored) {
            }
        }
        if (device == null) {
            Log.i(TAG, "USB event " + action + " device=null");
        } else {
            Log.i(TAG, String.format(
                    "USB event %s device=%s vid=%04x pid=%04x",
                    action, device.getDeviceName(), device.getVendorId(), device.getProductId()));
        }
    }
}
