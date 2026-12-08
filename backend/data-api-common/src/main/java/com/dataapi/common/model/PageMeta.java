package com.dataapi.common.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class PageMeta {

    /** OFFSET or CURSOR */
    private String mode;
    private Integer page;
    private Integer pageSize;
    private Long total;
    private Boolean hasMore;
    private String nextCursor;
}
