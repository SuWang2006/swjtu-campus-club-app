# 西南交通大学 · 校园社团活动平台

用来发布社团公告、组织活动和管理报名。社团负责人提交活动，教师审核通过后，学生就能在活动页找到并报名。网页可以切换 EN / CN。

## 怎么打开

先装好 JDK 21，再在项目目录运行下面的命令。

```sh
./start-local.sh
```

打开 [http://localhost:8080](http://localhost:8080)。第一次启动会下载依赖并打包。终端关闭后，网站会继续运行。

关网站时回到项目目录运行下面的命令。

```sh
./stop-local.sh
```

如果 8080 正在使用，可以运行 `./start-local.sh 8090`，再打开 [http://localhost:8090](http://localhost:8090)。启动日志在 `run-logs/server.log`。开发时也可以用 `./run` 在终端前台运行，按 Ctrl+C 停止。

## 怎么登录

在登录页选对应角色。下面四个账号的演示密码都是 `swjtu123`。

| 角色 | 显示名称 | 账号 |
| --- | --- | --- |
| 学生 | 倪开渊 | `2024116952` |
| 教师 | 高熙溯 | `T-00891` |
| 社团负责人 | ACM 协会 | `ACM-001` |
| 管理员 | 管理员 | `A-DEMO` |

## 每个角色能做什么

- **学生**可以浏览活动和地图、报名或候补、取消报名、查看电子票和导出日历。也可以关注社团，或者向正在招新的社团提交申请。
- **教师**在审核页查看待审核和已审核活动，可以通过或退回修改。新的审核请求会出现在通知里。打开社团详情可以关注或取消关注。
- **社团负责人**只在活动页看到本协会的公开活动。在「活动管理」里可以发布活动、修改资料并送审。发布公告时，协会由账号决定。已发布活动提交修改后会重新审核，已有报名会保留。
- **管理员**在活动页查看公开活动，可以打开管理总览查看社团、审核数量和审计记录。在社团详情可以关注或取消关注。

点通知右侧的箭头会把这一条标为已读，并打开对应页面。活动详情、社团详情和负责人管理卡片在桌面端以浮窗打开。

## 数据存在哪里

网站从 `data/campus_club.mv.db` 读取当前数据。启动时会把活动和报名导出为 CSV，放到 `data/csv_snapshots/`。重启会继续使用已有的活动、公告和报名。

EN / CN 切换使用预先写好的界面文案。活动审核通过后直接发布已保存的内容。公告翻译默认关闭，可以通过 `LIBRETRANSLATE_URL` 接入自行运行的 LibreTranslate 服务。

## 怎么跑测试

```sh
./kotlin test
```

测试会检查登录权限、教师审核、活动发布、社团公告、通知已读、报名和候补等流程。并发测试会模拟 200 人同时抢 50 个名额。GitHub Actions 也会运行同一条命令。

## 目录

| 目录 | 内容 |
| --- | --- |
| [domain](domain/) | 活动状态、报名和候补规则、业务接口 |
| [database](database/) | H2 数据库、演示数据和 CSV 导出 |
| [server](server/) | Kotlin 服务端、Pebble 页面和静态资源 |
| [docs](docs/) | 项目 Backlog、架构与分工文档、演示材料 |

## 打包和部署

```sh
./kotlin package -m server -f executable-jar
java --enable-native-access=ALL-UNNAMED -jar build/tasks/_server_executableJarJvm/server-jvm-executable.jar
```

仓库里有 [Dockerfile](Dockerfile) 和 [Render 配置](render.yaml)。Docker 构建时会先生成 JAR，运行时直接启动这个 JAR。

| 环境变量 | 用途 |
| --- | --- |
| `PORT` | 网站端口，默认 `8080` |
| `DEV_MODE` | 默认开启演示模式。设为 `false` 后关闭演示管理员登录、切换账号和重置数据接口 |
| `PUBLIC_BASE_URL` | 设置二维码使用的网站地址 |
| `SESSION_SECRET` | 设置会话签名密钥，填写 64 位十六进制字符 |
| `LIBRETRANSLATE_URL` | 可选的公告翻译服务地址 |

## 项目资料

- [产品 Backlog](docs/Project-Backlog-Campus-Club-App-v2.xlsx)
- [架构与设计记录](docs/wiki/Architecture-and-ADRs.md)
- [小组分工](docs/wiki/Team-4-Member-Slices.md)
- [图片和字体来源](CREDITS.md)
- 早期版本的[桌面演示](docs/swjtu-club-demo.mp4)、[手机演示](docs/swjtu-club-mobile.mp4)和[双屏演示](docs/swjtu-club-dual-demo.mp4)
