package io.github.rurulalanana.starter.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.github.rurulalanana.starter.entity.GbStream;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/** 直播流表 Mapper。 */
@Mapper
public interface GbStreamMapper extends BaseMapper<GbStream> {

    /** 原子登记新会话。保留配置列，显式覆盖上一轮 SSRC、端口、Call-ID 和地址（含 NULL）。 */
    @Insert("""
            INSERT INTO gb_stream AS s (stream_key, device_id, channel_id, stream_name, app,
                ssrc, rtp_port, stream_type, state, call_id, transport, start_time, update_time,
                http_flv, ws_flv, hls, webrtc, rtsp, rtmp)
            VALUES (#{streamKey}, #{deviceId}, #{channelId}, #{streamName}, #{app},
                #{ssrc}, #{rtpPort}, #{streamType}, #{state}, #{callId}, #{transport}, #{startTime}, NOW(),
                #{httpFlv}, #{wsFlv}, #{hls}, #{webrtc}, #{rtsp}, #{rtmp})
            ON CONFLICT (stream_key) DO UPDATE SET
                device_id = EXCLUDED.device_id, channel_id = EXCLUDED.channel_id,
                stream_name = EXCLUDED.stream_name, app = EXCLUDED.app,
                ssrc = EXCLUDED.ssrc, rtp_port = EXCLUDED.rtp_port, stream_type = EXCLUDED.stream_type,
                state = EXCLUDED.state, call_id = EXCLUDED.call_id, transport = EXCLUDED.transport,
                start_time = EXCLUDED.start_time, update_time = NOW(), http_flv = EXCLUDED.http_flv,
                ws_flv = EXCLUDED.ws_flv, hls = EXCLUDED.hls, webrtc = EXCLUDED.webrtc,
                rtsp = EXCLUDED.rtsp, rtmp = EXCLUDED.rtmp
            WHERE s.start_time IS NULL OR s.start_time < EXCLUDED.start_time
               OR (s.start_time = EXCLUDED.start_time AND s.state <> 'CLOSED'
                   AND NOT (s.state = 'ONLINE' AND EXCLUDED.state = 'NEGOTIATING'))
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int register(GbStream stream);

    /** 按启动时读取的快照批量收敛，不关闭初始化期间重新建立的流。 */
    @Update("""
            <script>
            UPDATE gb_stream s SET state = 'CLOSED', update_time = NOW()
            FROM (VALUES
            <foreach item="row" collection="rows" separator=",">
                (CAST(#{row.id} AS bigint), CAST(#{row.startTime} AS timestamp))
            </foreach>
            ) snapshot(id, started)
            WHERE s.id = snapshot.id AND s.start_time IS NOT DISTINCT FROM snapshot.started
                AND s.state != 'CLOSED'
            </script>
            """)
    int closeSnapshots(@Param("rows") List<GbStream> rows);

    /** 同键换流后，旧快照不能关闭新会话。CLOSED 是终态，只有 register 可以开启下一轮。 */
    @Update("""
            UPDATE gb_stream SET state = #{state}, update_time = NOW()
            WHERE stream_key = #{key} AND start_time IS NOT DISTINCT FROM #{started}
              AND state <> 'CLOSED' AND state <> #{state}
            """)
    int transition(@Param("key") String key, @Param("started") LocalDateTime started,
                   @Param("state") String state);

}
