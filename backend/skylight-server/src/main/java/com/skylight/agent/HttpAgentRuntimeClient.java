package com.skylight.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 调 AgentArts 运行时的一次 {@code POST /invocations}。
 *
 * <p>宿主只发结构化 JSON，不理解语义、不判定——这两件事都在运行时里。
 *
 * <p>序列化交给 Spring 的 RestClient（Boot 4 自带 Jackson 3），本类不直接
 * 依赖任何 JSON 库，换版本时不用改代码。
 *
 * <p><b>签名这一层尚未实现</b>：本地联调指向 {@code stub_runtime.py}（同一份
 * {@code dispatch.handle_invocation}，只是没有 IAM 签名）；上云时把
 * {@code agent.runtime.url} 换成真实网关并补 AK/SK 签名即可，宿主逻辑不用改。
 */
public class HttpAgentRuntimeClient implements AgentRuntimeClient {

    private final URI endpoint;
    private final RestClient client;

    public HttpAgentRuntimeClient(String url, int timeoutMs) {
        this.endpoint = URI.create(url);
        HttpClient jdk = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> invoke(Map<String, Object> payload) throws Exception {
        try {
            return client.post()
                    .uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("运行时调用失败：" + e.getClass().getSimpleName(), e);
        }
    }
}
