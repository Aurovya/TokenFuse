package com.aroura.logistics.service;

public interface NotificationSender {
    boolean submit(String dispatchId, String orderNo, String phone, long templateId);
}
