# TRAE 审查队列

通用审查席的工作队列。每次运行取「待审」里的第一条，审完把结论写成
reviews/<单号>-review.md，并把该条目移到「已审」标明结论。

条目格式（由 Muse 追加，材料一律随条目放在 reviews/materials/<单号>/ 里，
自包含，不依赖跨仓访问）：

- [ ] <单号> | 目标：<仓库>@<分支或提交> | 材料：reviews/materials/<单号>/ | 派单日期：<日期>

## 待审

（空）

## 已审

- [x] d72d7f37 | 目标：wherevercode-agent@fix/hand-security-audit-d72d7f37 | 结论：approve（reviews/d72d7f37-review.md）| 2026-12-05 试跑
