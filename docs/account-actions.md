# 注册、作者打赏和 Wura 充值

客户端沿用应用的 Iwara API 主机。以下字段依据 Iwara 公开网页客户端 3.3.7 核对，服务端可能调整接口。

## 作者主页

[作者资料页](https://www.iwara.tv/chunk-6222.a4ea633c4806051fa513.js)将作者作为收款人，来源类型为 `user`。[打赏表单](https://www.iwara.tv/chunk-1507.19591b24a6cfa0361701.js)使用账号余额和收款人的 `creatorProgram` 字段。

- 只接受作者资料中明确的布尔值 `true`。本人、访客、未知登录身份、缺少权限字段或只有导航参数时隐藏按钮。会员身份和关注关系不会授予收款权限。
- [主客户端](https://www.iwara.tv/main.838884031a28ff0e346d.js)通过 `GET /user` 读取 `user.id` 和 `balance`。输入整单位 Wura，确认后重新读取作者资料和付款账号。只向已核对的作者提交一次 `POST /user/{id}/donate`，请求包含 `amount`、可选 `message` 和 `source`。
- 支付请求禁用自动重定向和重放。若发送后断线或服务端返回异常，先核对官方账单。应用不会要求输入支付卡信息。

## 邮箱注册

- [注册表单](https://www.iwara.tv/chunk-4922.228d82312992abed381a.js)使用邮箱、语言和由用户填写的图形验证码，验证码随 `X-Captcha` 提交。注册请求不附已有账号的登录凭证。
- [激活表单](https://www.iwara.tv/chunk-8206.a0e8b001206c815f6a00.js)使用邮件中 `/activate` 链接的 `userId`、`expires`、`hash`，以及昵称、用户名和密码。应用只解析来自 Iwara 的 HTTPS 链接，提交目的地固定为 `/user/activate`。请勿使用他人的激活链接。
- 激活后使用正常登录流程。原生表单不保存激活链接、验证码、密码或激活响应中的凭证。

## Wura 充值

- 「我的」使用当前会话的 `GET /user` 顶层 `balance`，账户 ID 和会话版本都匹配时才显示。未能读取余额时显示破折号，避免把网络错误显示为零余额。
- [官方钱包](https://www.iwara.tv/chunk-732.0f368fa0a9e180d2aa2f.js)提供四档购买入口。应用仅向 [Iwara Shop 商品页](https://iwara.shop/product/custom-bundle/) 传递面额选项，优先使用浏览器自定义标签页。商店负责订单和收款，价格、库存及可用支付方式以商店为准。
- 根据[官方兑换表单](https://www.iwara.tv/chunk-4685.74914a5ffffae426a8e4.js)，用户确认到账账号后，先复核当前登录身份，再向 `POST /user/vouchers` 提交 `code`。兑换码不写入持久化存储。请求不自动重发，不跟随重定向。结果未知时刷新余额并提示用户先核对记录。

## 验证范围

本地测试使用模拟服务和测试数据。未创建真实账号、支付打赏、下单或兑换真实兑换码。验证环境向验证码服务发出的匿名请求获得 HTTP 403，因此保留了手动打开官方注册页的选项。
