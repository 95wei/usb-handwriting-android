# 奎享雕刻安卓版

面向步进笔控写字机的独立安卓适配项目。手机或平板通过 USB OTG 连接写字机，可在设备上编辑、排版和预览笔记，也能打开电脑端奎享雕刻导出的兼容书写路径。书写时可以离线使用，电脑可以关机。

## 主要功能

| 功能 | 支持内容 |
| --- | --- |
| 编辑正文 | 手动输入、粘贴、清除和导入文本。支持 GBK、UTF-8、GB18030 和 UTF-16。可设置自动段落、字符缩进，以及全文第一行靠左、居中或靠右。 |
| 纸张和模板 | 设置纸张宽高、四边距、每页行数、字间距和字号比例。默认 145 × 180 mm、20 行、边距和字间距均为 0、字号 100%。模板保存纸张、字库、段落、首行和导入编码。正文可单独替换。 |
| 多字库混排 | 每次点「更新预览」，逐字从所选且包含该字的字库中随机选取。有一款字库能写就用该款。所有所选字库都缺这个字时，提示缺字并留出相应位置，其余文字照常排版书写。 |
| 纸面预览 | 预览按实际纸张比例显示，可翻页。打开大预览后可双指缩放、拖动或双击切换。编辑正文或字库时保留旧预览，点「更新预览」才生成新路径。 |
| USB 书写 | 书写当前预览页，或打开兼容的 `.gcode` 路径后书写。显示预计时间、已用时间和进度。点「开始书写」时固定当前任务，书写期间仍可准备下一页。前一页完成后，手动开始下一页。 |
| 暂停、继续和终止 | 暂停后可继续当前任务。终止时等待控制板停稳，再自动清除旧队列并保持 USB 连接。XY 留在停下的位置，笔高可以确认时自动抬笔。清除成功但笔高无法确认时，提示检查笔尖。 |
| 中断恢复 | 拔线或退出后，重新连接时检查控制板状态。如果还有旧任务，使用「清除旧任务」清空队列，再从新任务的第一笔开始。可查看和复制连接与运行记录。 |

## 设备和文件要求

- 安卓 9 及以上，设备支持 USB Host/OTG。使用 USB 数据线和支持数据传输的 OTG 转接头。
- 当前适配的 USB 芯片为 CH340（`1A86:7523`），串口为 115200、8N1。适配对象是一台采用 Grbl 1.1f 系列固件、步进轴抬落笔的写字机。其他 USB 芯片、固件和笔控方式需要另行验证。
- 当前书写路径以笔尖所在位置为原点，X 向右、Y 负向走向纸张下方，落笔相对起始笔高移动 4 mm。开始前将笔移到纸面左上角，确认起始笔高以及纸面右侧、下侧剩余的机械行程。
- `.gcode` 导入面向奎享雕刻「笔记 → 文件 → 导出 → 路径」生成的兼容文件，需要与本项目的抬落笔、XY 进给和回原点格式匹配。当前面向文本和书写路径；PDF、SVG 绘图及任意 CNC G-code 在当前范围之外。

## 怎么使用

1. 安装由源码构建的 APK，再用 OTG 数据线连接写字机。打开 App，点「连接写字机」并允许 USB 访问。
2. 在「编辑内容」输入或导入正文，选择字库和纸张设置，点「更新预览」。已有兼容 G-code 时，也可以在书写区点「打开」导入。
3. 在预览中确认页码、笔画范围和缺字提示，把笔尖放到这次的起点，点「开始书写」。正常写完会回到本次起点。首次适配另一台机器时，先取下笔，用一个字确认移动方向和终止行为。
4. 需要中途结束时点「终止」。若因拔线等原因中断，重新连接后按界面提示检查写字机状态。只有旧队列还可能存在时才需要手动点「清除旧任务」。

## 从源码构建

使用 Windows PowerShell 7、Zulu JDK 17、Android SDK Platform 35 和 Android SDK Build-Tools 35。把依赖按下表放到工程里，脚本会递归查找 `android.jar` 和 `aapt2.exe`。

| 构建输入 | 位置 |
| --- | --- |
| Zulu JDK 17 | `drafts/android-tools/zulu*/bin/java.exe` |
| Android SDK Platform 35 | `drafts/android-tools/platform35/` 下的 `android.jar` |
| Android SDK Build-Tools 35 | `drafts/android-tools/build35/` 下的 `aapt2.exe`、`zipalign.exe` 和 `lib/` |
| usb-serial-for-android 3.10.0 AAR | `drafts/android-tools/usb-serial.aar`，Maven 坐标 `com.github.mik3y:usb-serial-for-android:3.10.0` |
| AndroidX Core 1.12.0 AAR | `drafts/android-tools/androidx-core.aar`，Maven 坐标 `androidx.core:core:1.12.0` |
| 含 80 个 `.gfont` 的 ZIP | 使用你有权使用的兼容字库。原版回归使用 `33_kvenjoy_66` 等字库，脚本通过 `-FontPack` 接受 ZIP 路径。 |
| 兼容性测试样板 | 在电脑端用 `33_kvenjoy_66` 字库，按默认纸张设置排版「写字测试」，导出路径并保存为 `app/assets/writing-sample.gcode`。基准样板为 20 笔，轨迹范围 16.712 × 7.166 mm。 |
| 启动图标 | 把有权使用的方形 PNG 放到 `app/res/drawable-nodpi/ic_launcher_art.png`。可用自选 PNG；当前本地版本使用 128 × 128 的原版图案。 |

下载入口：[Zulu JDK](https://www.azul.com/downloads/?package=jdk#zulu)、[Android SDK Build-Tools](https://developer.android.com/tools/releases/build-tools)、[USB 串口库 3.10.0](https://github.com/mik3y/usb-serial-for-android/releases/tag/v3.10.0)、[AndroidX Core](https://developer.android.com/jetpack/androidx/releases/core#1.12.0)。

在仓库根目录运行：

```powershell
& .\app\build.ps1 -FontPack 'D:\字库\gfonts.zip'
```

脚本运行路径、模拟串口和笔记排版测试，然后打包、签名并输出 `drafts/android-tools/build-*/plotter.apk`。首次构建会生成本机测试签名。覆盖安装需要与已安装版本使用同一签名，使用不同签名构建时请先备份所需内容再卸载旧包。

## 当前版本和验证

当前源码版本为 **0.11**。书写使用毫米相对位移，直接发送预览路径上的点间距离。首段小位移用于核对控制板回报，回报与指令不符时停止后续移动。控制板上报的坐标用于校验，机器剩余行程仍由操作者确认。

已通过签名、字库、路径排版和串口模拟回归，覆盖报告单位不一致、重连清队列、暂停与终止、缺字留空和预览分页。较早版本在目标写字机上完成过实际书写；0.11 的完整实机验证仍待完成。

仓库提供项目源码、测试代码和构建脚本。原版图标、字库、测试样板、带原版素材的 APK 和签名密钥保留在本地。第三方依赖的许可证见 [第三方软件声明](app/assets/third-party-notices.txt)。
