# MangaVision Pro 项目工程规范

> 本文件记录本项目反复踩过的坑与固化做法。全局行为准则见 ~/.dsh/AGENTS.md，工作区资产/凭据见 E:\file\deepseek harness\ds\AGENTS.md。

## 1. 版本发布全流程铁律（最高优先级·血泪教训）

### 1.1 发布新版本必须"三件套"齐全，缺一不可
每次发版必须同时完成以下三项，否则老版本用户**永远收不到更新**：
1. push 代码到 main（不带 [skip ci]，触发 GitHub Actions 构建）
2. CI 构建成功后，apk/ 目录里出现 MangaVisionPro-vX.Y.Z.apk 和 latest.apk
3. **手动创建 Git tag vX.Y.Z + GitHub Release，并上传 APK 作为 Release asset**

**根因**：App 的 UpdateChecker 检查更新读的是接口
https://api.github.com/repos/liwoniu0-sketch/mangavision-pro/releases/latest
它返回的 tag_name 和 assets[].browser_download_url 来自 **Release**，不是仓库 apk/ 目录。
只推代码和 apk/ 而不建 Release，releases/latest 仍停留在旧版本 → 老用户检查更新永远显示"已是最新"。
v4.6.0 发布时就是因为这个坑，补建 tag+Release 后更新链路才真正生效。

### 1.2 上传 Release 附件前必须核对 APK 字节数
CI 的 apk/ 提交是 push 之后由 Actions 异步完成的。本地 apk/latest.apk 可能还是**上一个版本**。
- 上传前先核对：远端 apk/MangaVisionPro-vX.Y.Z.apk 的 size 必须等于本地待传文件 size
- 若本地是旧的，从 raw.githubusercontent 下载远端正确 APK 再上传
- v4.6.0 曾误传旧包（20382681 字节 vs 正确 20399509 字节），实测发现后删除错误 asset 重传

### 1.3 版本号同步递增
build.gradle 的 versionCode 和 versionName 每次发版必须同步 +1（如 22→23、4.5.0→4.6.0），否则 App 端版本比较失效。

## 2. 更新系统设计（v4.6.0 定型）

### 2.1 单一下载实现，禁止双轨并存
首页和设置页**必须都走 ApkDownloader**（OkHttp 多源流式下载）。
曾因设置页残留旧的 UpdateChecker.download()（系统 DownloadManager）导致在 HyperOS/MIUI 上启动失败——这是"更新卡住/失败"的根因。新增下载入口时禁止再引入 DownloadManager。

### 2.2 检查更新必须区分三态
UpdateChecker.checkDetailed() 返回 CheckOutcome 三态：NewVersion / UpToDate / Failed。
**严禁**把网络失败当 null 然后误报"已是最新"——这会骗过用户，让他以为没更新。

### 2.3 下载源探测注意 chunked
ApkDownloader.probe() 里 len < 0 表示 chunked 传输（jsDelivr/Fastly 常见），不能因此判定源不可用，否则会跳过本来可用的源。

### 2.4 设置页常驻明文下载地址
设置页"关于与更新"区常驻显示真实下载直链 + 复制/浏览器打开按钮，地址固定指向 latest.apk。自动更新失败时用户仍可手动下载。

## 3. 批量导出目录规则（v4.6.0 定型）

- 选文件夹批量汉化 → 所有图片输出到导出根目录下**单一子目录** "{yyyyMMdd_HHmmss}_{原文件夹名}"
- 该子目录内文件名 = 相对路径把 / 替换为 _（如 第01话/001.jpg → 第01话_001.png），防同名覆盖且保证单条重试可定位原文件
- 多选/单张图片 → 直接平铺在导出根目录，不建子目录
- 实现位置：BatchState.batchSubDir 在 start() 时按 scan.isFolder 生成；ImageScanner.createOutputFile 的 subDir 参数控制

## 4. 验证方式

- 本机无 Java/Gradle/Android SDK，无法本地编译。真实编译**只能靠 GitHub Actions**。
- push 后必须主动跟踪 Actions run 直到 conclusion=success，重点看 Verify Keystore / Build Release APK / Verify Signature SHA256 / Publish APK 四步。
- 发布后必须实测 releases/latest 返回新 tag 且 asset 的 size 与 CI 产物一致。
- 静态可查项：Kotlin 括号平衡、XML 用 XmlDocument 解析、binding ID 与代码引用一致、无遗留旧 API 调用。
