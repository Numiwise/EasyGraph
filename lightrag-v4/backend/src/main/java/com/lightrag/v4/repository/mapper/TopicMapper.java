package com.lightrag.v4.repository.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lightrag.v4.domain.Topic;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface TopicMapper extends BaseMapper<Topic> {
}