package io.github.rurulalanana.starter.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.rurulalanana.starter.entity.GbRecordPlanChannel;
import org.apache.ibatis.annotations.Mapper;

/** 录像计划-通道关联表 Mapper。 */
@Mapper
public interface GbRecordPlanChannelMapper extends BaseMapper<GbRecordPlanChannel> {
    record Count(String planId, int total) {}

    @org.apache.ibatis.annotations.Select("""
            SELECT plan_id, count(*)::int AS total FROM gb_record_plan_channel
            WHERE device_id IS NOT NULL AND device_id <> ''
            GROUP BY plan_id
            """)
    java.util.List<Count> counts();

}
