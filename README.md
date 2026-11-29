# 抖音TV（DouyinTV）

Android TV / 电视盒子上刷抖音的原生客户端。屏幕上全部是原生控件——取数用的网页被挪到屏幕外，一个像素都看不到，不是网页套壳。

## 为什么这么做

抖音推荐流依赖 `a_bogus` 签名（时间戳 + UA + canvas/audio 指纹），本地算出来的和真浏览器不一致会被风控拦掉。所以让一个真实的 WebView 在后台加载 `douyin.com`，旁听它自己发出的 `/aweme/v1/web/tab/feed/` 响应，把 JSON 交给原生播放器播。签名、cookie、风控全由页面自己处理，抖音改算法不用跟着改。

写操作（点赞/收藏）无法自行生成签名，走页面自己的 `fetch`；失败时按 `aweme_id` 找回 DOM 按钮点击；仍失败就如实显示状态码，不假装成功。

## 现状

| 项 | 值 |
|---|---|
| 版本 | 0.6.5（versionCode 18） |
| minSdk / targetSdk | 23 / 34 |
| 播放器 | AndroidX Media3 (ExoPlayer) 1.4.1 |
| 真机 | TCL 85Q9L Pro，4GB 内存 |
| 包大小 | 3.6 MB |

## 功能

- 推荐流（不是精选），每批 4–6 条，队列不足自动补货
- 原生播放：H.264 优先，多 CDN 镜像自动换线，`MirrorMemory` 记住哪个域名在用户宽带上通
- 上下键切视频，左右键调进度，进度条可拖（松手才 seek）
- 跨启动去重：`WatchHistory` 存 `aweme_id`，上限 2000，12 轮无新内容才允许重复
- 点赞 / 收藏，结果回显在屏幕上
- 电视没有鼠标也能登录：白色指针 + 合成触摸，贴边继续按可滚网页
- 电视没有输入法也能登录：长按 OK 弹出手机号 / 验证码面板（隐藏 EditText + 自绘数字键盘）
- 手机专用虚拟遥控（只在检测到手机时创建），用来在没有电视的场合测按键

## 目录结构

```
app/src/main/java/com/dyintv/probe/
  FeedEngine.java      隐藏 WebView：加载、注入、响应旁听、补货、去重
  FeedParser.java      /tab/feed/ JSON → Item（29 条单测）
  PlayerActivity.java  播放器主界面：双 ExoPlayer、按键、手势、登录模式
  MainActivity.java    体检页：接口探测、日志、手动补货
  RemotePointer.java   电视上的鼠标指针（向 WebView 派发真实触摸）
  RemotePad.java       手机虚拟遥控（合成 KeyEvent）
  InputPad.java        手机号 / 验证码输入面板
  PlaybackBar.java     进度条（3dp 细线 + 40dp 触摸热区）
  MirrorMemory.java    CDN 域名成功率记忆
  WatchHistory.java    跨启动去重
app/src/main/assets/
  engine.js            页面内脚本：劫持 fetch/XHR、登录扫描、fit/pan、输入注入、点赞收藏
  probe.js             体检页探测脚本
docs/技术方案.md        设计决策、每次改动的根因、踩过的坑
```

## 构建

需要 JDK 17、Android SDK 34（含 build-tools）和 Gradle 8.13+。

```bash
export ANDROID_HOME=/path/to/android-sdk
gradle :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

仓库里没有 `gradlew`（构建环境用的是系统 gradle）。在别的机器上第一次构建前，建议本地生成一次 wrapper，避免 gradle 版本漂移：

```bash
gradle wrapper --gradle-version 8.13
```

release 使用 debug 签名，方便直接覆盖安装（个人自用，不上架）；`minifyEnabled=false`，出问题时堆栈和日志能直接看。

## 版本历史

| 版本 | 内容 |
|---|---|
| 0.6.5 | 登录页一直转圈：轮询从 20 秒延长到 2 分钟，20 秒无内容自动重载一次，右下角显示页面加载诊断 |
| 0.6.4 | 重写"能不能滚"的判断：改用 `window.innerWidth` 比、滚不动时放开 `overflow`、兜底量 `getBoundingClientRect` 并整页平移 |
| 0.6.3 | 修掉"贴边瞬移"：页面完整可见时不再派发触摸滑动（会被抖音当成切 tab） |
| 0.6.2 | 滚动降到 0.2 屏/秒；修好登录页文字层被网页盖住、右下角看不见状态 |
| 0.6.1 | 滚动改为按时间折算距离，固定 0.5 屏/秒 |
| 0.6.0 | 支持在电视上输手机号 / 验证码 |
| 0.5.x | 指针不出屏、贴边滚动、手机虚拟遥控 |
| 0.5.0 | 点赞、收藏 |
| 0.4.x | 进度条可拖、上下键切换、跨启动去重 |
| 0.3.x | 原生播放 + 多镜像重试（修首播 2004） |
| 0.2 | 命中推荐流 |
| 0.1 | 体检页（32 个接口全 200） |

更细的根因分析见 [`docs/技术方案.md`](docs/技术方案.md)。

## 已知限制

- 登录态存在 WebView cookie 里，卸载重装或清数据就要重新登录
- 点赞 / 收藏依赖页面 DOM，抖音改版会失效；失败会显示状态码
- 贴边滚动遇到 transform 布局时走"整页平移"，平移后原生指针不跟随，按信息键复位
- 页面是桌面布局，靠 `zoom` 缩到屏宽；极端版式下右侧仍可能被切
- 没有做多账号、没有做下载、没有做评论

## 声明

个人学习与自用，不在应用商店分发。抖音的接口、页面结构与内容版权归字节跳动所有，随时可能变化；本项目不绕过付费或权限，也不提供任何内容的分发能力。
