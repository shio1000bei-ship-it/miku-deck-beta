package com.mikudeck.beta;

import android.service.notification.NotificationListenerService;

public class MikuNotificationListener extends NotificationListenerService {

    public interface ConnectionCallback {
        void onNotificationListenerConnected();
    }

    private static volatile ConnectionCallback connectionCallback;
    private static volatile boolean connected = false;

    public static void setConnectionCallback(ConnectionCallback cb) {
        connectionCallback = cb;
        if (connected && cb != null) {
            cb.onNotificationListenerConnected();
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        ConnectionCallback cb = connectionCallback;
        if (cb != null) {
            cb.onNotificationListenerConnected();
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        connected = false;
    }
}
