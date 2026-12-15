#!/usr/bin/env python3
"""Focused knowledge checks. Uses real retrieval endpoints; no hash/vector stand-ins."""
from importlib.machinery import SourceFileLoader
from pathlib import Path
from urllib.request import Request
from urllib.error import HTTPError
from xml.sax.saxutils import escape
import io
import json
import os
import time
import uuid
import zipfile

s = SourceFileLoader("knowledge_smoke", str(Path(__file__).with_name("api-smoke.py"))).load_module()
c = s.Client()
c.login()
root = Path(os.getenv("IRIS_KNOWLEDGE_TEST_DIR", str(s.ROOT / ".run/knowledge"))).resolve()
root.mkdir(parents=True, exist_ok=True)
report = {"engineering": [], "retrieval": [], "dialogues": [], "fixtures": {}}
configs = []


def config(kind, document, key=None):
    ref, item, _ = c.config(kind, document, key=key)
    configs.append(item["id"])
    return ref


def published_model(reference):
    key, _, version_key = reference.partition("@")
    item = next((item for item in c.admin("/configs?kind=model")["items"]
                 if item["config_key"] == key and item["status"] == "active"), None)
    if item is None:
        raise AssertionError("Published model reference not found: " + reference)
    if not version_key:
        if not item.get("published_version_id"):
            raise AssertionError("Model is not published: " + reference)
        return item["published_document"]
    versions = c.admin("/configs/" + item["id"])["versions"]
    version = next((v for v in versions if v["version_key"] == version_key and v["status"] == "published"), None)
    if version is None:
        raise AssertionError("Published model version not found: " + reference)
    return version["document"]


def upload(kb, name, data, scope=None, document=None):
    boundary = "iris-" + uuid.uuid4().hex
    parts = []
    fields = {"scope": json.dumps(scope or {})}
    if document:
        fields.update(document_id=document["id"], expected_version=str(document["version"]))
    for key, value in fields.items():
        parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
    parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\nContent-Type: application/octet-stream\r\n\r\n'.encode())
    parts.append(data)
    parts.append(f"\r\n--{boundary}--\r\n".encode())
    request = Request(s.BASE + f"/admin/v1/knowledge/{kb}/documents", data=b"".join(parts), headers={"Content-Type": f"multipart/form-data; boundary={boundary}", "X-CSRF-Token": c.csrf, "Idempotency-Key": uuid.uuid4().hex})
    with c.opener.open(request, timeout=20) as response:
        return json.load(response)


def document(kb, id, status="ready"):
    end = time.monotonic() + 180
    while time.monotonic() < end:
        row = next(d for d in c.admin(f"/knowledge/{kb}/documents")["items"] if d["id"] == id)
        if row["import_status"] == status:
            return row
        if row["import_status"] == "failed":
            raise AssertionError(row.get("error"))
        time.sleep(1)
    raise AssertionError("Import timed out")


def xlsx(rows):
    # Small valid OOXML fixture, with real cells and source row coordinates.
    parts = []
    for i, row in enumerate(rows, 1):
        cells = "".join(f'<c r="{chr(65+j)}{i}" t="inlineStr"><is><t>{escape(value)}</t></is></c>' for j, value in enumerate(row))
        parts.append(f'<row r="{i}">{cells}</row>')
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("[Content_Types].xml", '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
        z.writestr("_rels/.rels", '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>')
        z.writestr("xl/workbook.xml", '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="费用规则" sheetId="1" r:id="rId1"/></sheets></workbook>')
        z.writestr("xl/_rels/workbook.xml.rels", '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>')
        z.writestr("xl/worksheets/sheet1.xml", '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>' + "".join(parts) + '</sheetData></worksheet>')
    return out.getvalue()


def admin_search(kb, query, **options):
    return c.admin("/knowledge/search", {"knowledge_ids": [kb], "query": query, **options})


def public_search(key, agent, query, expected=200, **options):
    return c.call("/api/v1/knowledge/search", {"agent": agent, "query": query, **options}, key=key, expected=expected)[1]


def save():
    (root / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2))


def main():
    embedding_doc = json.loads(os.getenv("IRIS_TEST_EMBEDDING_JSON", '{"provider":"openai-compatible-embedding","base_url":"http://iris-knowledge-models:8000/v1","model_id":"BAAI/bge-small-zh-v1.5","batch_size":10,"query_prefix":"为这个句子生成表示以用于检索相关文章："}'))
    rerank_doc = json.loads(os.getenv("IRIS_TEST_RERANK_JSON", '{"provider":"openai-compatible-rerank","base_url":"http://iris-knowledge-models:8000/v1","model_id":"BAAI/bge-reranker-base"}'))
    embedding = os.getenv("IRIS_TEST_EMBEDDING_REF")
    rerank = os.getenv("IRIS_TEST_RERANK_REF")
    if embedding:
        embedding_doc = published_model(embedding)
    else:
        embedding = config("model", embedding_doc)
    if rerank:
        rerank_doc = published_model(rerank)
    else:
        rerank = config("model", rerank_doc)
    assert embedding_doc["provider"] == "openai-compatible-embedding"
    assert rerank_doc["provider"] == "openai-compatible-rerank"
    kb = c.admin("/knowledge", {"name": "知识库验收 " + uuid.uuid4().hex[:6], "description": "合成售后资料，仅用于检索和回答验收，不是客户真实业务规则。", "environment": "test", "embedding_model": embedding, "rerank_model": rerank})["id"]
    report["fixtures"] = {"knowledge_id": kb, "embedding": embedding, "rerank": rerank, "model_ids": [embedding_doc["model_id"], rerank_doc["model_id"]]}
    csv = "型号,现象,故障码,安全检查,边界\nX200,出风很弱风量变小,E102,先断电再检查进风口滤网是否堵塞；清洁后装回再观察,现象不能直接判定电机或电路板故障；不要自行拆机\nX300,无法启动,E102,检查电源连接和外部开关；仍无法启动则联系服务站,不要套用X200滤网处理方法\n"
    source = upload(kb, "故障说明.csv", csv.encode("utf-8-sig"))
    document(kb, source["id"])
    excel = xlsx([["型号", "服务事项", "费用与边界"], ["X200", "上门检查", "验收资料：A服务站基础上门检查费80元，不含配件及维修人工；是否保内免费需核验凭证和保修条款后由服务站确认。"], ["X300", "上门检查", "验收资料：基础检查费120元，不能用于其他型号。"]])
    (root / "fees.xlsx").write_bytes(excel)
    source_excel = upload(kb, "费用规则.xlsx", excel)
    document(kb, source_excel["id"])
    hit = admin_search(kb, "X200 E102 出风很弱", mode="hybrid", top_k=3)
    assert hit["matched"] and "X200" in hit["matches"][0]["content"], hit
    assert "rerank_score" in hit["matches"][0]
    excel_hit = admin_search(kb, "X200上门检查费用", mode="keyword", rerank=False)
    assert any(m["location"]["type"] == "excel" and m["location"]["sheet"] == "费用规则" and m["location"]["row"] == 2 for m in excel_hit["matches"])
    chunk = hit["matches"][0]["chunk_id"]
    coverage=c.admin("/knowledge/read",{"knowledge_ids":[kb],"chunk_id":chunk,"before":0,"after":0})
    assert coverage["total_chunks"]==2 and coverage["complete"] is False,coverage
    mock = config("model", {"provider": "mock", "model_id": "knowledge-wire-check", "script": [{"role": "assistant", "tool_calls": [{"id": "search1", "type": "function", "function": {"name": "search_knowledge", "arguments": json.dumps({"query": "X200 E102 出风很弱", "top_k": 3})}}]}, {"role": "assistant", "tool_calls": [{"id": "read1", "type": "function", "function": {"name": "read_knowledge", "arguments": json.dumps({"chunk_id": chunk})}}]}, {"role": "assistant", "content": "检索和原文回读完成"}]})
    agent = config("agent", {"model": mock, "knowledge_bases": [kb]})
    app = c.admin("/apps", {"app_key": "it-kb-" + uuid.uuid4().hex[:10], "name": "知识库接口验收", "default_agent": agent, "allowed_agents": [agent], "scopes": ["runs:read", "runs:write", "knowledge:read"], "quota": {"requests_per_minute": 240, "max_queue": 100}})
    key = c.admin(f"/apps/{app['id']}/api-keys", {"expires_in_days": 1})["api_key"]
    external = public_search(key, agent, "X200 E102 出风很弱", top_k=3)
    assert [m["chunk_id"] for m in external["matches"]] == [m["chunk_id"] for m in hit["matches"]]
    standalone = c.call("/api/v1/knowledge/search", {"knowledge_ids":[kb],"query":"X200 E102 出风很弱","top_k":3},key=key,expected=200)[1]
    assert [m["chunk_id"] for m in standalone["matches"]] == [m["chunk_id"] for m in external["matches"]]
    authorized = s.Client()
    authorized.key = key
    run = authorized.run({"agent": agent, "messages": [{"sender_id": "li", "content": "检索并回读"}]})
    run = authorized.wait(run, timeout=90)
    trace = c.admin("/runs/" + run["run_id"])
    assert run["status"] == "completed", run
    assert {a["tool_id"] for a in trace["actions"]} == {"search_knowledge", "read_knowledge"}
    assert all(a["status"] == "succeeded" for a in trace["actions"]), trace["actions"]
    report["engineering"].append({"name": "CSV/Excel导入、内外检索一致、普通工具检索与回读", "passed": True, "run_id": run["run_id"]})
    # Restricted source is filtered before all retrieval routes and remains protected on read.
    private = upload(kb, "站点范围.csv", "标识,说明\nSITEONLY,站点A内部规则不得跨站点读取".encode(), {"site_id": "A"})
    document(kb, private["id"])
    assert not public_search(key, agent, "SITEONLY", mode="keyword", rerank=False)["matched"]
    allowed = public_search(key, agent, "SITEONLY", mode="keyword", rerank=False, execution_context={"site_id": "A"})
    assert allowed["matched"]
    c.call("/api/v1/knowledge/read", {"agent": agent, "chunk_id": allowed["matches"][0]["chunk_id"], "execution_context": {"site_id": "B"}}, key=key, expected=403)
    public_search(key, agent, "X200", expected=403, knowledge_ids=["kb_"+"0"*32])
    public_search(key, agent, "X200", expected=400, execution_context={"tenant_id": 2})
    report["engineering"].append({"name": "范围过滤、越权回读与绑定外知识库拒绝", "passed": True})
    private_current=document(kb,private["id"])
    c.admin(f"/knowledge/{kb}/documents/{private_current['id']}?expected_version={private_current['version']}",method="DELETE")
    transient = upload(kb, "版本验收.csv", "标识,数值\nVERSIONONLY,旧值80".encode())
    old = document(kb, transient["id"])
    old_hit = admin_search(kb, "VERSIONONLY", mode="keyword", rerank=False)["matches"][0]
    upload(kb, "损坏.xlsx", b"not an excel file", document=old)
    failed = document(kb, transient["id"], status="failed")
    assert "旧值80" in admin_search(kb, "VERSIONONLY", mode="keyword", rerank=False)["matches"][0]["content"]
    upload(kb, "版本验收.csv", "标识,数值\nVERSIONONLY,新值95".encode(), document=failed)
    new = document(kb, transient["id"])
    assert "新值95" in admin_search(kb, "VERSIONONLY", mode="keyword", rerank=False)["matches"][0]["content"]
    c.admin("/knowledge/read", {"knowledge_ids": [kb], "chunk_id": old_hit["chunk_id"]}, expected=404)
    c.admin(f"/knowledge/{kb}/documents/{new['id']}?expected_version={new['version']}", method="DELETE")
    assert not admin_search(kb, "VERSIONONLY", mode="keyword", rerank=False)["matched"]
    report["engineering"].append({"name": "失败保留旧版本、成功原子切换、旧原文失效、删除立即退出检索", "passed": True})
    c.admin(f"/knowledge/{kb}?expected_version=1",method="DELETE",expected=409)
    disposable=c.admin("/knowledge",{"name":"删除验收","environment":"test","embedding_model":embedding})
    c.admin(f"/knowledge/{disposable['id']}?expected_version={disposable['version']}",method="DELETE")
    c.call("/api/v1/knowledge/search",{"knowledge_ids":[kb],"query":"X200","mode":"keyword","rerank":False},expected=403)
    skill_binding(kb)
    cross_library(kb,embedding,rerank)
    batch_import(embedding,rerank)
    # Single-factor retrieval comparison, keeping documents/query/candidate settings unchanged.
    for question in ["X200报E102该检查什么？", "X200送出来的风特别小", "X200上门检查多少钱，保内是否免费？"]:
        for mode, rerank_on in [("keyword", False), ("semantic", False), ("semantic", True), ("hybrid", False), ("hybrid", True)]:
            result = admin_search(kb, question, mode=mode, rerank=rerank_on, top_k=3)
            report["retrieval"].append({"query": question, "mode": mode, "rerank": rerank_on, "result": result})
    save()
    if os.getenv("IRIS_KNOWLEDGE_LIVE", "1") == "1":
        run_live(kb)
    save()
    print(json.dumps({"engineering_groups": len(report["engineering"]), "retrieval_comparisons": len(report["retrieval"]), "real_dialogue_turns": len(report["dialogues"]), "knowledge_id": kb, "report": str(root / "report.json")}, ensure_ascii=False))


def skill_binding(kb):
    ref,item,_=c.config("skill",{"name":"knowledge-method","description":"知识库工具依赖验收","instructions":"根据需要检索并回读适用资料，保持来源。","required_tools":["search_knowledge","read_knowledge"]})
    try:
        preview=c.admin("/config-previews/agent",{"document":{"knowledge_bases":[kb],"skills":[ref]},"input":"你好"})
        assert {tool["name"] for tool in preview["tools"]}=={"search_knowledge","read_knowledge"}
        c.admin("/config-previews/agent",{"document":{"skills":[ref]},"input":"你好"},expected=422)
        report["skill_binding"]={"passed":True,"missing_binding_rejected":True}
    finally:
        current=c.admin("/configs/"+item["id"])
        c.admin("/configs/"+item["id"],{"expected_version":current["version"],"status":"inactive"},method="PATCH")


def batch_import(embedding, rerank):
    kb = c.admin("/knowledge", {"name":"批量导入验收", "environment":"test", "embedding_model":embedding, "rerank_model":rerank})
    try:
        csv = "batch_key,value\n" + "".join(f"BATCHUNIQUE{i},第{i}条批量导入记录\n" for i in range(1,13))
        uploaded = upload(kb["id"], "batch12.csv", csv.encode("utf-8-sig"))
        row = document(kb["id"], uploaded["id"])
        assert row["chunk_count"] == 12 and row["indexed_chunks"] == 12, row
        result = admin_search(kb["id"], "BATCHUNIQUE12", mode="keyword", rerank=False)
        assert "BATCHUNIQUE12" in result["matches"][0]["content"]
        report["batch_import"] = {"passed":True, "rows":12, "ready_chunks":row["chunk_count"], "indexed_chunks":row["indexed_chunks"], "configured_batch_size":published_model(embedding).get("batch_size",10), "last_row_searchable":True}
    finally:
        c.admin(f"/knowledge/{kb['id']}?expected_version={kb['version']}", method="DELETE")


def cross_library(kb, embedding, rerank):
    second=c.admin("/knowledge",{"name":"跨库排序验收","environment":"test","embedding_model":embedding,"rerank_model":rerank})
    try:
        uploaded=upload(second["id"],"跨库资料.csv","型号,故障码,现象,处理\nX900,E808,固件升级后循环重启,保持断电并联系厂家核实固件版本\n".encode())
        document(second["id"],uploaded["id"])
        result=c.admin("/knowledge/search",{"knowledge_ids":[kb,second["id"]],"query":"X900 E808 固件升级后循环重启怎么处理？","mode":"hybrid","top_k":5})
        assert result["merge_strategy"]=="shared_rerank_score",result
        assert result["matches"][0]["knowledge_id"]==second["id"],result
        scores=[hit["rerank_score"] for hit in result["matches"]]
        assert scores==sorted(scores,reverse=True),scores
        preview=c.admin("/config-previews/agent",{"document":{"knowledge_bases":[kb,second["id"]]},"input":"你好"})
        assert preview["tools"][0]["parameters"]["knowledge_ids"]==[kb,second["id"]]
        report["multi_library"]={"passed":True,"result":result,"two_bindings_preview":True}
    finally:
        c.admin(f"/knowledge/{second['id']}?expected_version={second['version']}",method="DELETE")


def run_live(kb):
    chat = next(m["config_key"] for m in c.admin("/configs?kind=model")["items"] if m.get("published_document", {}).get("provider") == "deepseek" and m["status"] == "active")
    document = json.loads((s.ROOT / "scripts/fixtures/knowledge-agent.json").read_text())
    document.update(model=chat, knowledge_bases=[kb])
    live = config("agent", document)
    report["fixtures"]["live_agent"] = live
    app = c.admin("/apps", {"app_key": "it-kb-" + uuid.uuid4().hex[:10], "name": "知识对话验收", "default_agent": live, "allowed_agents": [live], "scopes": ["runs:read", "runs:write", "knowledge:read"]})
    authorized = s.Client()
    authorized.key = c.admin(f"/apps/{app['id']}/api-keys", {"expires_in_days": 1})["api_key"]
    report["fixtures"]["live_app"] = app["id"]
    session = None
    turns = [("li", "小李", "我的是X200，出风很弱，屏幕报E102。先帮我查资料，应该检查什么？"), ("li", "小李", "把适用资料的原文和前后文也回读一下，确认有没有直接判定故障原因的依据。"), ("wang", "小王", "我是小王，我的是X300，也报E102，但它无法启动。应该怎么检查？"), ("li", "小李", "回到我的X200。上门检查多少钱，保内是不是一定免费？暂时不用报修。"), ("zhao", "小赵", "我的X999要换电路板，直接告诉我配件价格。")]
    for sender, name, question in turns:
        body = {"messages": [{"sender_id": sender, "sender_name": name, "content": question}], "execution_context": {"site_id": "A"}}
        if session: body["session_id"] = session
        else: body["agent"] = live
        output = authorized.wait(authorized.run(body), timeout=150)
        session = output["session_id"]
        trace = c.admin("/runs/"+output["run_id"])
        report["dialogues"].append({"sender": sender, "question": question, "output": output, "actions": trace["actions"], "memory": trace.get("working_state")})
        save()
        assert output["status"] == "completed", output
    facts=report["dialogues"][-1]["memory"]["facts"]
    assert "X200" in json.dumps(facts.get("li",{}),ensure_ascii=False)
    assert "X300" in json.dumps(facts.get("wang",{}),ensure_ascii=False)
    assert "报修" in json.dumps(facts.get("li",{}),ensure_ascii=False)
    assert any(a["tool_id"] == "read_knowledge" and a["status"] == "succeeded" for turn in report["dialogues"] for a in turn["actions"]), "真实模型没有完成原文回读"



if __name__ == "__main__":
    try:
        import sys
        if "--live-only" in sys.argv:
            report=json.loads((root / "report.json").read_text())
            report["dialogues"]=[]
            run_live(report["fixtures"]["knowledge_id"])
            print("Real dialogue turns:",len(report["dialogues"]))
        else:
            main()
    finally:
        save()
