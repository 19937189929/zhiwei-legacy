# Java 后端开发规范

文件编号：YF-RD-003　　版本：V2.4

## 一、技术栈

- JDK 21、Spring Boot 3.2、Spring Cloud 2023；
- 持久层 MyBatis-Plus；简单的单表查询用 Lambda 条件构造器，联表、聚合、条件更新写在 XML 中，禁止使用 `@Select` / `@Update` 注解拼 SQL；
- 缓存 Redis 7，消息队列 RabbitMQ，搜索 Elasticsearch 8。

## 二、命名

- 类名使用大驼峰，方法名与变量名使用小驼峰，常量全部大写并用下划线分隔；
- 布尔变量不加 `is` 前缀（避免与 getter 冲突）；
- 表名使用 `业务前缀_名词`，如 `kb_document`；字段使用小写下划线。

## 三、分层

Controller 只做参数校验和结果包装，不写业务逻辑；Service 负责业务编排和事务；Mapper 只做数据访问。领域规则（状态流转、权限判断）优先放在实体或领域对象中，避免散落在多个 Service。

## 四、事务

1. 事务注解只加在 Service 的 public 方法上，统一写 `@Transactional(rollbackFor = Exception.class)`；
2. 同一个类内部的方法调用不会经过代理，被调用方法上的事务注解不生效；
3. 事务内**禁止**调用远程服务、发送 HTTP 请求或删除文件，这些操作放到事务提交之后执行；
4. 需要发送消息的，写入事务消息表（outbox），由中继在事务提交后投递。

## 五、并发

- 计数类更新使用 `SET count = count + #{delta}` 的原子更新，禁止"先查后改"；
- 状态流转使用条件更新（CAS）：`UPDATE ... SET status = 新状态 WHERE id = ? AND status = 旧状态`，影响行数为 0 时视为并发冲突；
- 分布式锁只用于定时任务防重入，业务互斥优先使用数据库行锁。

## 六、异常与日志

业务异常统一抛 `BizException` 并带错误码，由全局异常处理器转换成统一的响应格式。日志使用 SLF4J 占位符，禁止字符串拼接；禁止在日志中输出密码、令牌、身份证号等敏感信息。

## 七、接口

- 所有 ID 以字符串返回前端，避免 JavaScript 的 Number 精度丢失；
- 分页接口统一返回 `records / total / page / size`；
- 时间统一使用东八区，格式 `yyyy-MM-dd'T'HH:mm:ss`。
