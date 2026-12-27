package com.aroura.logistics.dto;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.validation.constraints.AssertTrue;
import javax.validation.constraints.Max;
import javax.validation.constraints.Min;
import lombok.Data;
import org.springframework.format.annotation.DateTimeFormat;

@Data
public class PageQuery {
    @Min(1)
    private int page = 1;
    @Min(1) @Max(200)
    private Integer perPage;
    @Min(1) @Max(200)
    private int size = 20;
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate startDate;
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate endDate;

    @AssertTrue(message = "结束日期不能早于开始日期")
    public boolean isRangeValid() {
        return startDate == null || endDate == null || !endDate.isBefore(startDate);
    }

    public int limit() {
        return perPage == null ? size : perPage;
    }

    public long offset() {
        return (long) (page - 1) * limit();
    }

    public Map<String, Object> result(long count, List<Map<String, Object>> rows) {
        Map<String, Object> result = new HashMap<>();
        result.put("page", page);
        result.put("perPage", limit());
        result.put("count", count);
        result.put("rows", rows);
        return result;
    }
}
