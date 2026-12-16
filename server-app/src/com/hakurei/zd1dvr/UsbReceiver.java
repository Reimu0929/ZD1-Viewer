package com.hakurei.zd1dvr;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbManager;
import android.os.Build;

public final class UsbReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
            Intent service = DvrService.intent(context, DvrService.ACTION_USB_ATTACHED);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
        } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
            if (DvrService.getInstance() != null) {
                context.startService(DvrService.intent(context, DvrService.ACTION_USB_DETACHED));
            }
        }
    }
}
