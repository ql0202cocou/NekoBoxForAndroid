package libcore

import (
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"time"
)

// 订阅与规则资源的下载错误经 JNI 回到应用：应用把异常栈写进日志，用户分享日志时
// Util.redactSecrets 只去掉凭据形态的内容，保留 URL 路径。订阅地址常在路径或查询串里
// 带令牌，而 Go 的 *url.Error 会把整条请求地址写进错误文本（只隐去 userinfo 的密码），
// url.Parse 的报错也带原文。错误离开 libcore 前，其中的地址只保留 scheme 与主机。

// errHTTPSDowngrade：https 请求被重定向到非 https 地址。缺省策略会照常跟随，同主机时
// 还继续带上显式的 Authorization 头（SetURL 把链接里的 userinfo 转成了 Basic 认证），
// 订阅内容与凭据随之失去传输保护。用户自己填的 http 入口不受影响
var errHTTPSDowngrade = errors.New("refused a redirect from https to a non-https URL")

// SetURL 解析失败时的固定报错：url.Parse 的报错及其内层错误都会引用输入片段
var errInvalidURL = errors.New("invalid URL")

// 与 net/http 的缺省上限相同
const maxHTTPRedirects = 10

// newDownloadClient 构造下载用的 http.Client：所有下载客户端都从这里建，统一带上 checkHTTPRedirect，
// 免得新加的客户端漏掉重定向策略，跟随 https→http 跳转把 Authorization 头带出去
func newDownloadClient(transport http.RoundTripper, timeout time.Duration) *http.Client {
	return &http.Client{Transport: transport, Timeout: timeout, CheckRedirect: checkHTTPRedirect}
}

// checkHTTPRedirect 是所有下载客户端共用的重定向策略：在缺省策略之外拒绝 https 降级
func checkHTTPRedirect(req *http.Request, via []*http.Request) error {
	if len(via) >= maxHTTPRedirects {
		return fmt.Errorf("stopped after %d redirects", maxHTTPRedirects)
	}
	if req.URL.Scheme != "https" {
		for _, previous := range via {
			if previous.URL.Scheme == "https" {
				return errHTTPSDowngrade
			}
		}
	}
	return nil
}

// redactURLError 把 *url.Error 里的地址换成 redactedURL，保留 Op 与内层错误（errors.Is 照常可用）。
// 内层也是 *url.Error 时一并处理；其他错误原样返回
func redactURLError(err error) error {
	urlErr, ok := err.(*url.Error)
	if !ok {
		return err
	}
	return &url.Error{Op: urlErr.Op, URL: redactedURL(urlErr.URL), Err: redactURLError(urlErr.Err)}
}

// redactedURL 只留 scheme://host（含端口）；解析不了或没有主机时不显示
func redactedURL(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Host == "" {
		return "(url not shown)"
	}
	return parsed.Scheme + "://" + parsed.Host
}

// httpStatusError 只用状态码和标准原因短语：响应正文与服务端自填的原因短语都可能回显请求地址或令牌。
// 未登记的状态码（520 等）没有标准短语，只给状态码
func httpStatusError(response *http.Response) error {
	response.Body.Close()
	if text := http.StatusText(response.StatusCode); text != "" {
		return fmt.Errorf("HTTP %d %s", response.StatusCode, text)
	}
	return fmt.Errorf("HTTP %d", response.StatusCode)
}
