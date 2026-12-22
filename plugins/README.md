# 梗库插件（按需导入，不内置）

QQ Max **不内置任何梗库数据**。梗库作为一个 JSON 插件文件单独下载、按需导入；
不导入时聊天功能完全正常，只是模型不会触发 `[查梗:关键词]`。

## 现成插件

两个词库内容有重叠，**选一个导入即可**（同时导入会出现同名/相似词条）。

### 1. `memewiki.meme.json`（推荐，体积小）

由 [thawline/dsh-memewiki](https://github.com/thawline/dsh-memewiki) 的 8504 条网络梗转换而来：

- 文件：`plugins/memewiki.meme.json`（约 2.5 MB）
- 原始地址（可直接在手表上「从 URL 安装」里粘贴）：

```
https://raw.githubusercontent.com/dsdzm/QQMax/main/plugins/memewiki.meme.json
```

### 2. `astrbot-memewiki.meme.json`（梗百科，释义更长）

由 [rein1t/astrbot_plugin_memewiki](https://github.com/rein1t/astrbot_plugin_memewiki) 的
`data/memes.db`（梗百科 8468 条）转换而来，含完整「含义 / 用法 / 出处 / 补充」：

- 文件：`plugins/astrbot-memewiki.meme.json`（约 12.5 MB）
- 压缩版：`plugins/astrbot-memewiki.meme.json.gz`（约 4.9 MB，推荐手动手表下载用）
- 原始地址：

```
https://raw.githubusercontent.com/dsdzm/QQMax/main/plugins/astrbot-memewiki.meme.json
```

```
https://raw.githubusercontent.com/dsdzm/QQMax/main/plugins/astrbot-memewiki.meme.json.gz
```

## 在手表上导入

QQ Max → **AI 机器人设置** → **主动 · 梗库插件 · DSH** 分区：

1. **从 URL 安装梗库插件**：默认已填好上面的地址，点「下载并导入」。
2. 或 **导入梗库 JSON 插件**：用系统文件选择器选本地的 `.json` / `.json.gz`。
3. **梗库插件状态 / 清空**：查看已导入插件与条数，或一键清空。

导入成功后状态栏会显示 `梗库 8504 条（dsh-memewiki）`，模型即可在回复里用
`[查梗:关键词]` 查询含义。支持放多个插件文件（同名会覆盖），也支持 `.json.gz`。

## JSON 格式

最小示例：

```json
{
  "name": "我的梗库",
  "version": "1",
  "memes": [
    {
      "title": "急了",
      "tags": "网络用语、情绪、调侃",
      "summary": "形容对方被戳中痛点后情绪激动、急于辩解的样子。",
      "aliases": "急急急、你急了"
    }
  ]
}
```

也兼容：

- 顶层直接是数组：`[{"title": "...", "summary": "..."}]`
- 简单词表：`{"梗名": "释义", ...}`

条目字段别名：`title` 可用 `name/word/meme/term`，`summary` 可用
`desc/description/meaning/explanation/usage/text`，`tags` 可用 `tag`，
`aliases` 可用 `alias/aka`；数组或逗号分隔字符串都接受。

## 本地文件位置

导入后插件保存在应用私有目录（无需存储权限）：

```
filesDir/qqmax_bot/memes_plugins/<文件名>.json
```

删除应用数据或卸载会一并清除，重新导入即可。
