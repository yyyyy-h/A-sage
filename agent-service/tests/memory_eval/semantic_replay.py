"""Opt-in. Only these fixed synthetic sentences are sent to the configured provider."""
import json
from app.embedding import SiliconFlowEmbedding
from .ablation import ROOT


def main():
    items = ["以后每周什么时候理账？", "我通常怎样确定杯把？",
             "从现在起周五晚上要接父亲，固定改到周六开店前在店里对账。",
             "我的习惯是先捏三个杯型，让人试握，再定把手。"]
    items += ["我喜欢"+a+"，平时"+b
              for a in ["室内攀岩","剪辑视频","晒太阳","去书店","山地骑行","逛菜场","画油画","社区活动"]
              for b in ["搭地铁","不喝咖啡","七点吃饭","睡前听歌","在家做饭"]]
    provider = SiliconFlowEmbedding.from_env()
    vectors = []
    for i in range(0,len(items),24):
        vectors.extend(provider.embed(items[i:i+24]).vectors)
    ROOT.mkdir(parents=True, exist_ok=True)
    data = dict(zip(items, vectors, strict=True))
    (ROOT / "semantic897.json").write_text(json.dumps(data), encoding="utf8")


if __name__ == "__main__":
    main()
