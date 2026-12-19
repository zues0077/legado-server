---
title: 部署运维笔记：用 JAVA_TOOL_OPTIONS 降低空闲内存占用
status: note
date: 2026-12-18
---

# 部署运维笔记：用 JAVA_TOOL_OPTIONS 降低空闲内存占用

> 这是一条**部署调优经验**，不是代码缺陷记录。
> 上游镜像没有"内存泄漏" bug，本项目源码也无需为此改动。
> 记录目的：重建容器或升级镜像时，别漏掉这个启动参数，否则空闲内存会回到 ~280 MiB。

## 1. 现象

新部署的实例、一个书源都没有添加的空闲状态下，容器 RSS 稳定在约 **277 MiB**，
CPU 0.08%，没有任何后台下载任务。看起来"什么都没干却占了不少内存"。

## 2. 根因（为什么不是 bug）

- 镜像运行阶段是 `eclipse-temurin:17-jre`，启动命令由 Gradle `application` 插件生成的
  `/app/bin/legado-server` 脚本执行，入口脚本只做 `/data` 权限准备和降权，**不注入任何 JVM 参数**。
- 因此 JVM 用的是默认堆策略：最大堆 = 容器可见内存的 25%，默认 G1 GC。
  在内存较大的宿主机上，JVM 会按"堆可以很大"来规划并提交内存，
  即使业务空闲，RSS 也维持在两百多 MiB。
- 卸载掉书源解析、缓存数据后内存并不会回落——这是 JVM 的堆提交行为，不是泄漏。
- 上游仓库没有任何相关的 issue / 讨论 / 修复提交；其官方阿里云部署模板
  (`computenest/template.yaml`) 本身就是通过 `JAVA_TOOL_OPTIONS` 来调 JVM 内存的，
  说明这是被认可的配置方式。
- 注意：`gradle.properties` 里的 `-Xmx6g` 只作用于 Gradle **构建**进程，与运行时无关，
  改它对容器内存没有效果。

## 3. 关键机制

Gradle 生成的启动脚本会读取这些环境变量并拼进 `java` 命令行：

```
DEFAULT_JVM_OPTS  JAVA_OPTS  LEGADO_SERVER_OPTS
```

JVM 自身还会读取通用的 `JAVA_TOOL_OPTIONS` / `JDK_JAVA_OPTIONS`。
所以**不需要改代码、不需要 fork、不需要重新构建镜像**——`docker run` 时加一个环境变量即可。

## 4. 实测有效配置

在 `docker run` 时加入：

```sh
-e JAVA_TOOL_OPTIONS='-Xms32m -Xmx128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=64m -Xss512k -XX:TieredStopAtLevel=1'
```

各参数意图：

| 参数 | 作用 |
|------|------|
| `-Xms32m -Xmx128m` | 把堆限制在 32–128 MiB，是降内存最有效的一项 |
| `-XX:+UseSerialGC` | 小堆下单线程 GC，省掉 G1 的线程与数据结构开销 |
| `-XX:MaxMetaspaceSize=160m` | 限制元空间上限（类元数据） |
| `-XX:ReservedCodeCacheSize=64m` | 限制 JIT 代码缓存 |
| `-Xss512k` | 降低每线程栈大小 |
| `-XX:TieredStopAtLevel=1` | 只做 C1 编译，减少 JIT 线程与代码缓存 |

启动日志会出现一行确认参数被吸收：

```
Picked up JAVA_TOOL_OPTIONS: -Xms32m -Xmx128m ...
```

## 5. 实测结果

同一镜像、同一数据卷、零书源空闲状态：

| | 调整前 | 调整后 |
|---|---|---|
| 容器 RSS | ~277 MiB | ~77 MiB（降约 72%） |
| 启动耗时 | 正常 | 正常（约 1 秒，反而略快） |
| 功能 | 正常 | 正常（登录、书库、书源管理、healthz 均验证通过） |

## 6. 什么时候需要重新带上这个参数

- 手动 `docker rm` 后重新 `docker run` 重建容器时；
- 升级到新版镜像、重新创建容器时；
- 换机器部署、从 compose 重新拉起时。

用 compose 管理的，把下面的环境变量写进对应 service 的 `environment` 即可持久生效：

```yaml
environment:
  JAVA_TOOL_OPTIONS: >-
    -Xms32m -Xmx128m -XX:+UseSerialGC
    -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=64m
    -Xss512k -XX:TieredStopAtLevel=1
```

## 7. 取舍与提醒

- 128 MiB 堆是按"轻量自用、零到少量书源"调的。若书源很多、并发搜索多、或开漫画/有声缓存，
  可能需要上调 `-Xmx`（如 192m/256m）并去掉 `TieredStopAtLevel=1`，避免频繁 GC 影响体验。
- 参数值来自通用 JVM 经验 + 本机实测，不是上游给出的基准；换环境后建议用 `docker stats` 复测。
- 结论：**这是部署层配置，不应改成代码改动**。把参数固化到镜像或 build 脚本收益有限，
  还会增加与上游同步的合并成本；优先用环境变量。
