package com.zhiwei.agent.common.config;

import java.time.ZoneId;
import java.util.TimeZone;

/**
 * 固定 JVM 默认时区，在每个服务的 main 方法里、SpringApplication.run 之前调用。
 * <p>
 * 代码里的 LocalDateTime.now()、YearMonth.now()、LocalDate.now() 以及 @Scheduled 的 cron 都按 JVM 默认时区计算；
 * 数据库连接按 Asia/Shanghai 读写 DATETIME，SQL 里的 NOW() 也是东八区。如果服务部署在默认 UTC 的容器 / 服务器上：
 * 账期在北京时间每月 1 日 08:00 才切换（额度按错月份记）、每日导出次数 08:00 才重置、
 * 定时任务整体偏移 8 小时、Java 写入的时间与 NOW() 写入的时间差 8 小时（"处理中是否超时"之类的比较出错）。
 * 本地开发机碰巧是东八区，所以平时看不出来。可以用环境变量 APP_TIMEZONE 覆盖。
 */
public final class AppTimeZone {

    public static final String DEFAULT = "Asia/Shanghai";

    private AppTimeZone() {
    }

    public static void init() {
        String zone = System.getenv("APP_TIMEZONE");
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneId.of(zone == null || zone.isBlank() ? DEFAULT : zone)));
    }
}
