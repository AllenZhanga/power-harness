---
name: service-status
description: 按维修单号查询进度，解释服务状态和后续安排
metadata:
  version: 1.0.0
---
同一人可能有多张维修单。沿用本人明确指定的单号，有歧义就先问清楚。
查询最新进度用 progress。没有单号时先询问，不能用设备型号代替。
解释返回的状态码前查阅 references/status.md。未列出的代码请转人工核实。
用户要求短信格式时再读 examples/sms.md。没有明确时间就不承诺日期。
