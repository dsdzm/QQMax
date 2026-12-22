#!/usr/bin/env python3
"""把 astrbot_plugin_memewiki 的 data/memes.db 转成 QQMax 梗库 JSON 插件格式。

输出结构（QQMax BotMemes 插件）：
{"name","version","description","source","memes":[{"title","tags","summary","aliases"}]}
"""
import json, re, sqlite3, sys, collections

SRC = sys.argv[1] if len(sys.argv) > 1 else '/tmp/memes_full.db'
OUT = sys.argv[2] if len(sys.argv) > 2 else '/workspace/qqmax/plugins/astrbot-memewiki.meme.json'
MAX_SUMMARY = 1200

PUNCT_RE = re.compile(r'[\s…\.。，,、；;：:「」『』“”"\'（）()【】\[\]\-—~～!！?？/\\|*#]+')
NON_DEF_HEAD = re.compile(r'^(演化|演变|衍生|延伸|补充|示例|依据|扩展|更新|传播|时间线|注意|争议|相关)')


def norm(s):
    return PUNCT_RE.sub('', (s or '')).lower()


def similar(a, b):
    na, nb = norm(a), norm(b)
    if not na or not nb:
        return False
    k = 20
    pa, pb = na[:k], nb[:k]
    return pa == pb or (len(pa) >= 10 and pa in nb) or (len(pb) >= 10 and pb in na)


def contained(text, body):
    nt, nb = norm(text), norm(body)
    if len(nt) < 8 or not nb:
        return False
    return nt[:16] in nb or nt[:max(8, len(nt) // 2)] in nb


def clean(s):
    s = (s or '').replace('\r\n', '\n').replace('\r', '\n')
    s = s.replace('\u200b', '').replace('\ufeff', '')
    s = s.replace('**', '').replace('__', '')
    s = re.sub(r'[ \t]+', ' ', s)
    s = re.sub(r' *\n *', '\n', s)
    s = re.sub(r'\n{3,}', '\n\n', s)
    return s.strip()


LABEL_RE = re.compile(r'^(含义|概述|定义|简介|释义|意思|用法|常见用法|使用|怎么用|常见表达|出处|来源|源自|出自|起源|补充|补充说明|其他|其它)[\s：:]*')
LEAD_RE = re.compile(r'^(含义|概述|定义|简介|释义|意思)[\s：:]*')
SOURCE_LEAD_RE = re.compile(r'^(出处|来源|源自|出自|起源)[\s：:]*')
USAGE_LEAD_RE = re.compile(r'^(用法|常见用法|使用|怎么用|常见表达)[\s：:]*')


def strip_label(text):
    """去掉 text 开头自带的小节标题，返回 (正文, 标签词类型)。"""
    m = LABEL_RE.match(text or '')
    if not m:
        return (text or '').strip(), ''
    label = m.group(1)
    rest = (text or '')[m.end():].strip()
    if not rest:
        return (text or '').strip(), ''
    kind = ''
    if LEAD_RE.match(label):
        kind = '含义：'
    elif SOURCE_LEAD_RE.match(label):
        kind = '出处：'
    elif USAGE_LEAD_RE.match(label):
        kind = '用法：'
    return rest, kind


def dedupe_join(values, limit):
    seen, out = set(), []
    for v in values:
        v = (v or '').strip()
        if not v:
            continue
        k = v.lower()
        if k in seen:
            continue
        seen.add(k)
        out.append(v)
    s = '、'.join(out)
    if len(s) > limit:
        s = s[:limit]
        if '、' in s:
            s = s[:s.rfind('、')]
    return s.rstrip('、 ')


def parse_list(raw):
    try:
        v = json.loads(raw or '[]')
    except Exception:
        return []
    if not isinstance(v, list):
        return []
    return [str(x).strip() for x in v if str(x).strip()]


def contact_source_early(summary):
    """summary 里前 2/3 处出现独立的「来源/出处」小节标题时，说明它是拼起来的摘要。"""
    m = re.search(r'[\s\n]?(?:来源|出处)[\s：:]', summary)
    return bool(m) and m.start() < max(30, len(summary) * 2 // 3)


def build_summary(title, tags, usage, origin, other, summary):
    usage, origin, other, summary = clean(usage), clean(origin), clean(other), clean(summary)
    nt = norm(title)

    # 丢弃只有标题、没有信息的段落
    def usable(t):
        return bool(t) and norm(t) != nt and len(norm(t)) >= 4

    usage = usage if usable(usage) else ''
    origin = origin if usable(origin) else ''
    other = other if usable(other) else ''
    summary = summary if usable(summary) else ''

    source_summary = bool(summary) and (
        summary.startswith(('来源', '出处')) or contact_source_early(summary)
    )
    other_def = bool(other) and not NON_DEF_HEAD.match(other) and (
        bool(LEAD_RE.match(other)) or (bool(summary) and similar(other, summary))
    )

    if other_def:
        core = other
    elif summary and not source_summary:
        core = summary
    elif usage:
        core = usage
    elif other:
        core = other
    elif origin:
        core = origin
    else:
        core = summary

    core_body, core_kind = strip_label(core)
    if re.match(r'^[-•*]\s', core_body):
        core_kind = core_kind or '用法：'
    body = (core_kind + core_body)[:520].strip() if core_kind else core_body[:520].strip()

    def add(text, default_label, limit):
        nonlocal body
        text = (text or '').strip()
        if not text or similar(text, body) or contained(text, body):
            return
        content, kind = strip_label(text)
        label = kind or default_label
        room = MAX_SUMMARY - len(body) - (1 if body else 0)
        if room < 30:
            return
        piece = (label + content)[:min(limit, room)].strip()
        if not piece:
            return
        body = (body + '\n' + piece).strip() if body else piece

    for text, label, limit in (
        (usage, '用法：', 620),
        (origin, '出处：', 460),
        (other, '补充：', 420),
    ):
        if not text or text == core:
            continue
        add(text, label, limit)

    if not body:
        body = (summary or usage or origin or other or '（暂无释义）')[:140]
    return body[:MAX_SUMMARY].strip()


def main():
    con = sqlite3.connect(f'file:{SRC}?mode=ro', uri=True)
    extras = {}
    for title, aliases, keywords in con.execute('select title, aliases, keywords from extras'):
        extras[title] = (parse_list(aliases), parse_list(keywords))

    memes, seen = [], set()
    stats = collections.Counter()
    for title, slug, tags, usage, origin, other, summary in con.execute(
            'select title, slug, tags, usage, origin, other, summary from memes order by rowid'):
        title = (title or '').strip()
        if not title or title.lower() in seen:
            continue
        seen.add(title.lower())
        tags_s = dedupe_join(re.split(r'[、,，/]', clean(tags)), 200)
        al, kw = extras.get(title, ([], []))
        al = [x for x in al if x.lower() != title.lower()]
        kw = [x for x in kw if x.lower() != title.lower()]
        aliases = dedupe_join(al + kw, 300)
        summ = build_summary(title, tags_s, usage, origin, other, summary)
        stats['total'] += 1
        if not summ:
            stats['empty_summary'] += 1
        memes.append({
            'title': title,
            'tags': tags_s,
            'summary': summ,
            'aliases': aliases,
        })

    n = len(memes)
    doc = {
        'name': 'astrbot-memewiki',
        'version': '1',
        'description': f'梗百科 {n} 条（由 AstrBot 插件 astrbot_plugin_memewiki 词库转换）',
        'source': 'https://github.com/rein1t/astrbot_plugin_memewiki',
        'memes': memes,
    }
    with open(OUT, 'w', encoding='utf-8') as f:
        json.dump(doc, f, ensure_ascii=False, separators=(',', ':'))
    print('wrote', OUT, n, 'entries', dict(stats))
    lens = [len(m['summary']) for m in memes]
    print('summary len min/avg/max', min(lens), sum(lens) // len(lens), max(lens))
    print('tags empty', sum(1 for m in memes if not m['tags']), 'aliases empty', sum(1 for m in memes if not m['aliases']))


if __name__ == '__main__':
    main()
