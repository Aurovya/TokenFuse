package com.aroura.logistics.dto;

import javax.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class OrderQuery extends PageQuery {
    @Size(max = 128)
    private String keyword;
    private Long merchantId;
    private Long channelId;
    @Size(max = 32)
    private String node;
    @Size(max = 16)
    private String slaStatus;
    private Boolean hasWaybill;
}
