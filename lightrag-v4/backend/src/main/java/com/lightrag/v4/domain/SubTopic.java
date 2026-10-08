package com.lightrag.v4.domain;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * SubTopic 领域对象（v1.0 内存版）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SubTopic {
    private String id;
    private String topicId;
    private String name;
    private String description;
    private int orderIdx;
    private String lightragInstanceId;   // 'g01_<topic_id>'
    private String neo4jLabel;
    private String status;               // pending / extracting / ready / failed
    private String promptProfile;
    private Instant finalizedAt;
}