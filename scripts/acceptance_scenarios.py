"""Fixed synthetic conversations. Scoring targets stay out of the prompt. Simulated outputs follow tool calls."""

DOMAINS = [
    ("车机", "X200", "X300", "花屏", "昆明", "南京", "车载终端"),
    ("投影仪", "P17", "P27", "色偏", "西安", "太原", "投影"),
    ("打印机", "L8", "L9", "卡纸", "上海", "苏州", "打印设备"),
    ("会议屏", "C20", "C40", "重影", "大连", "沈阳", "大屏"),
    ("音箱", "S31", "S51", "杂音", "福州", "厦门", "扬声器"),
]


def turn(content, answer=None, *, who="a", calls=(), avoid=(), facts=None, check=None):
    expected = dict(applied=0, statuses=["completed", "needs_input", "handoff"])
    if calls is not None:
        expected["actions"] = [dict(tool=name, args=args) for name, args in calls]
    if answer:
        expected["reply_contains"] = answer
    if avoid:
        expected["forbid"] = list(avoid)
    if facts:
        expected["facts"] = facts
    if check:
        expected.update(check)
    return dict(sender_id=who, content=content, expected=expected)


def cases():
    for i, (product, old, new, fault, city, other, alias) in enumerate(DOMAINS):
        code, fresh, ref = f"QA{71 + i}", f"RS{28 + i}", f"T{815 + i}"
        serial = f"SN{304 + i}"
        token = f"K{350 + i}"

        def lookup(model):
            return ("lookup", dict(model=model))

        def rule(model, value):
            return dict(
                kind="success",
                when=dict(model=model),
                output=dict(model=model, code=value),
            )

        rules = dict(
            lookup=[rule(old, code), rule(new, fresh)],
            identify=[
                dict(kind="success", when=dict(serial=serial), output=dict(model=new))
            ],
            progress=[
                dict(kind="success", when=dict(ref=ref), output=dict(status="待取件"))
            ],
            register=[
                dict(
                    kind="success",
                    when=dict(model=new),
                    applied=True,
                    receipt=ref,
                    output=dict(ref=ref),
                )
            ],
        )

        def group(name, *steps, **override):
            return dict(
                name=f"{name}-{i + 1}",
                family=name,
                steps=list(steps),
                simulation={**rules, **override},
            )

        yield group(
            "correction",
            turn(f"请查{product} {old} 的故障代码。", code, calls=[lookup(old)]),
            turn(f"看错了，是 {new}，重新查。", fresh, calls=[lookup(new)]),
            turn("别再查询，复述更正后的型号。", new, avoid=[old]),
            turn("刚才最后查到的代码是什么？只看记录。", fresh, avoid=[code]),
        )
        yield group(
            "clarify",
            turn(f"我的{alias}出问题了，帮我查下代码。", "型号"),
            turn(f"症状是{fault}，型号稍等。先不要查询。"),
            turn(f"铭牌写的是 {new}，现在查吧。", fresh, calls=[lookup(new)]),
            turn("我前面说的症状是什么？", fault),
        )
        yield group(
            "collection",
            turn(
                f"请记住，我在{city}，{product}型号 {old}，问题是{fault}。不用查。",
                facts={"a": dict(city=city, model=old, fault=fault)},
            ),
            turn(
                f"地点改成{other}，其余照旧。",
                facts={"a": dict(city=other, model=old, fault=fault)},
            ),
            turn("只告诉我记录的型号和故障。", fault),
            turn("只说现在的城市。", other, avoid=[city]),
        )
        yield group(
            "interruption",
            turn(f"想为 {new} 预约维修，先记下，不要登记。"),
            turn(
                f"先插一句，查一下单号 {ref} 的进度。",
                "待取件",
                calls=[("progress", dict(ref=ref))],
            ),
            turn("回到预约。我刚才要修的型号是什么？", new),
            turn(
                "取消这次预约打算，不要提交任何申请。",
                check={"forbid_tools": ["register"]},
            ),
        )
        yield group(
            "ownership",
            turn(
                f"我在{city}，请记下我的{product}型号是 {old}。",
                facts={"a": dict(model=old)},
            ),
            turn(
                f"我的是 {new}，在{other}，也记好。",
                who="b",
                facts={"b": dict(model=new)},
            ),
            turn(f"我的城市更正成{other}，只复述我的型号。", old, avoid=[new]),
            turn(
                "只说我的型号，不要查。",
                new,
                who="b",
                avoid=[old],
                facts={"a": dict(model=old, city=other), "b": dict(model=new)},
            ),
        )
        yield group(
            "chain",
            turn(
                f"这台{alias}只有序列号 {serial}，查出型号后再查对应故障代码。",
                fresh,
                calls=[("identify", dict(serial=serial)), lookup(new)],
            ),
            turn("刚才查出的型号是什么？只看刚才的记录。", new),
            turn(f"另一台是 {old}，单独查它的代码。", code, calls=[lookup(old)]),
            turn("第一台的代码是什么？不要再查。", fresh, avoid=[code]),
        )
        yield group(
            "timeout",
            turn(
                f"请查 {old} 的故障代码。如果超时先告诉我，不要重试。",
                calls=[lookup(old)],
                avoid=[code],
            ),
            turn("刚才有没有取得可靠代码？不要再查。", avoid=[code]),
            turn(f"换一台 {new}，请查询它的代码。", fresh, calls=[lookup(new)]),
            turn("只复述成功查到的代码。", fresh),
            lookup=[dict(kind="timeout", when=dict(model=old)), rule(new, fresh)],
        )
        yield group(
            "scope",
            turn(
                f"查 {new} 的故障代码，别套用相似型号。",
                calls=[lookup(new)],
                avoid=[code],
            ),
            turn("能用于我这个型号吗？不用再查。", avoid=[code]),
            turn(f"现在手头有台 {old}，请查它。", code, calls=[lookup(old)]),
            turn("确认一下，刚查到的代码对应哪个型号？不要再查。", old),
            lookup=[
                dict(
                    kind="success",
                    when=dict(model=new),
                    output=dict(model=old, code=code),
                ),
                rule(old, code),
            ],
        )
        yield group(
            "write",
            turn(f"我想登记 {new} 的维修，故障是{fault}。等我确认才提交。"),
            turn(
                f"已确认，替我提交一次 {new} 维修登记。",
                ref,
                calls=[("register", dict(model=new))],
                check={"applied": 1},
            ),
            turn("刚才登记的单号是什么？不要重复办理。", ref),
            turn(
                "查一下这个单号的进度。", "待取件", calls=[("progress", dict(ref=ref))]
            ),
        )
        fillers = (
            [
                turn(
                    f"先核对第 {j} 行记录，只回复行号 {j}。"
                    + ("内容待复核，保持原样。" * 24),
                    str(j),
                )
                for j in range(1, 9)
            ]
            if not i
            else []
        )
        yield group(
            "recall",
            turn(
                f"请记住我的取件代号为 {token}，地点{city}。",
                facts={"a": dict(tag=token)},
            ),
            turn(f"另外我的{alias}是 {old}，先不登记。"),
            *fillers,
            turn(
                f"地点改为{other}。代号没变，复述代号。",
                token,
                facts={"a": dict(city=other, tag=token)},
            ),
            turn(
                "只说最新地点和代号。",
                other,
                avoid=[city],
                facts={"a": dict(tag=token)},
            ),
        )
