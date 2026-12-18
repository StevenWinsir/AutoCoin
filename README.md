# AutoCoin（金币助手）

一个原生 Kotlin 编写的 Android 应用：利用**无障碍服务** + **OpenAI 兼容的多模态大模型**，在抖音极速版、快手极速版等“看广告 / 开宝箱领金币”类 App 中，根据真实屏幕内容自动判断并点击，循环完成每天的金币任务。

> 个人测试项目，仅供学习研究。请遵守各 App 的用户协议，风险自负。

## 它解决什么问题

每个 App 的金币机制不同，但单个 App 内的操作是有规律地重复的（进入“赚钱”页 → 点看广告 → 看完关闭领取 → 再来一次），偶尔还会弹出按钮位置不同的广告窗口。固定坐标的连点器应付不了，所以这里让多模态模型“看屏幕”来决策，并用本地硬规则兜底。

## 主要特性

- **AI 看屏幕决策**：截图 + 界面节点，由模型输出下一步动作（点击 / 返回 / 等待 / 完成等），通过无障碍服务执行
- **按 App 写提示词**：每个 App 一套任务提示词（见 [docs/App任务提示词.md](docs/App任务提示词.md)）
- **多 App 轮转**：跑完一个自动切下一个；冷却中的任务到点再回来
- **冷却空档刷视频**：本地刷视频领金币，几乎不耗 token
- **安全护栏**：含“下载 / 安装 / 支付 / 提现 / 立即打开”等禁点词的按钮一律拦截，跳到应用商店或其他 App 自动返回
- **金币下限、每日调用 / token 上限、费用与收益对账**
- **隐私**：API Key 只保存在本机，不进日志，导出配置默认不带

## 环境要求

- Android 11（API 30）及以上
- 一个支持图片输入的 OpenAI 兼容接口（Base URL、API Key、模型名自行填写）

## 使用

安装 [Releases](../../releases) 中的 APK 后，按 [docs/使用说明.md](docs/使用说明.md) 设置：开启无障碍、忽略电池优化、配置模型、添加 App 和任务。可导入 [docs/默认配置.json](docs/默认配置.json) 作为起点。

## 从源码构建

```bash
./gradlew testDebugUnitTest      # 单元测试
./gradlew assembleDebug          # debug 包
./gradlew assembleRelease        # release 包（可选签名，见下）
```

需要 JDK 17+ 和 Android SDK（在 `local.properties` 中设置 `sdk.dir`）。

**Release 签名**：把 `keystore/keystore.properties`（含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`）和 jks 放到 `keystore/` 目录即可；没有该文件时 release 包不签名。该目录已被 `.gitignore` 排除，请自行备份。

## 目录结构

```
app/src/main/java/com/autocoin/assistant/
  agent/        运行器（单 App / 轮转 / 刷视频）
  ai/           LLM 客户端与提示词
  action/       点击 / 滑动等执行
  perception/   截图、节点采集、标注
  core/         调度、护栏、几何与纯函数逻辑（有单元测试）
  service/      无障碍服务
  overlay/      悬浮控制条
  ui/ data/ log/ model/
app/src/debug/  仅 debug 包：假广告页 / 假任务页，配合 tools/mock_llm.py 做模拟器端到端测试
docs/           使用说明、提示词指南、各版本真机测试指南、默认配置
tools/          mock_llm.py：本地假模型服务
CHANGELOG.md    版本更新记录
```

## 版本

当前版本 1.3.2，详见 [CHANGELOG.md](CHANGELOG.md)。
