# ANT-BMS 手机 APP（GitHub Actions 自动打包 APK）

已把你调好的 **127 监控大屏 UI** 完整打包成原生安卓工程，内置 **纯 Kotlin MQTT 3.1.1 客户端**（零第三方库依赖，直连巴法云 `mqtt.bemfa.com:9501`、EMQX、自建 Mosquitto 均可）。

## 3 步让 GitHub 自动生成 APK

1. 登录 [GitHub](https://github.com/) → 新建一个仓库（例如 `ant-bms-app`，建议选 `Public` 或 `Private` 均可）。
2. 把本文件夹里的**全部文件**（**特别注意保留 `.github/workflows/build-apk.yml` 目录结构**）上传到仓库根目录并提交到 `main` 分支。
   - 不会用 git 命令也没关系：可以在电脑浏览器里点击 `Add file` → `Upload files`，把整个文件夹内容拖进去提交（若浏览器拖不进 `.github` 隐藏文件夹，点击 `Add file` → `Create new file`，文件名输入 `.github/workflows/build-apk.yml`，把文件内容粘贴进去即可）。
3. 打开仓库顶部的 **Actions** 标签 → 等约 **1~2 分钟** 编译变成绿色 ✅ → 点进去最下面 **Artifacts** → 下载 **`ANT-BMS-Monitor-APK`** 解压即可得到 `app-debug.apk`，发到手机安装！

## 安装后怎么配置
打开 APP → 切到 **参数设置**：
- **Broker 地址**：如 `mqtt.bemfa.com`（或你的 EMQX / 云服务器地址）
- **端口**：巴法云填 `9501`（标准 MQTT 填 `1883`）
- **Client ID**：巴法云填你的私钥 UID（切勿泄露给他人）
- **上报主题 (Topic)**：填 ESP32-S3 上报的主题（如 `bms`）
- 点击 **保存并重新连接 MQTT** 即可实时收到数据！
