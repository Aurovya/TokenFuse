package com.aroura.logistics.client;

import java.util.Collections;

import com.aroura.sentinel.service.api.domain.SendRequest;
import com.aroura.sentinel.service.api.domain.SendResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MsgNotificationSenderTest {
    private final MsgClient client = mock(MsgClient.class);
    private final MsgNotificationSender sender = new MsgNotificationSender(client);

    @Test
    void mapsDispatchToTemplateRequest() {
        when(client.send(any())).thenReturn(new SendResponse().setCode("0"));
        assertTrue(sender.submit("trace|attempt", "O-1", "13800000001", 7L));
        ArgumentCaptor<SendRequest> request = ArgumentCaptor.forClass(SendRequest.class);
        verify(client).send(request.capture());
        SendRequest sent = request.getValue();
        assertEquals("send", sent.getCode());
        assertEquals(Long.valueOf(7), sent.getMessageTemplateId());
        assertEquals("trace|attempt", sent.getMessageParam().getBizId());
        assertEquals("13800000001", sent.getMessageParam().getReceiver());
        assertEquals(Collections.singletonMap("orderNo", "O-1"), sent.getMessageParam().getVariables());
    }

    @Test
    void requiresExplicitAcceptance() {
        when(client.send(any())).thenReturn(null, new SendResponse().setCode("A0001"));
        assertFalse(sender.submit("first", "O-1", "13800000001", 3L));
        assertFalse(sender.submit("second", "O-1", "13800000001", 3L));
    }
}
