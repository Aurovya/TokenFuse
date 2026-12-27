package com.aroura.logistics.client;

import java.util.Collections;

import com.aroura.logistics.service.NotificationSender;
import com.aroura.sentinel.service.api.domain.MessageParam;
import com.aroura.sentinel.service.api.domain.SendRequest;
import com.aroura.sentinel.service.api.domain.SendResponse;
import org.springframework.stereotype.Component;

@Component
public class MsgNotificationSender implements NotificationSender {
    private final MsgClient client;

    public MsgNotificationSender(MsgClient client) {
        this.client = client;
    }

    @Override
    public boolean submit(String dispatchId, String orderNo, String phone, long templateId) {
        SendResponse response = client.send(new SendRequest()
                .setCode("send")
                .setMessageTemplateId(templateId)
                .setMessageParam(new MessageParam()
                        .setBizId(dispatchId)
                        .setReceiver(phone)
                        .setVariables(Collections.singletonMap("orderNo", orderNo))));
        return response != null && "0".equals(response.getCode());
    }
}
