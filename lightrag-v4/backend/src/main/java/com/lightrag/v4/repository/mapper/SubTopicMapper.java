package com.lightrag.v4.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.SubTopic;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

@Mapper
public interface SubTopicMapper extends BaseMapper<SubTopic> {
    List<SubTopic> selectByTopicId(String topicId);
}