package com.skylight.agent;

import java.util.Map;

/**
 * 运行时客户端。一个方法就够：把一次结构化调用发出去，拿回结构化响应。
 *
 * <p>分成接口是为了留出换传输的口子——本地联调用 HTTP 明文指向桩运行时，
 * 上云换成带 IAM 签名的实现，宿主那两轮逻辑一行都不用改。
 */
public interface AgentRuntimeClient {

    Map<String, Object> invoke(Map<String, Object> payload) throws Exception;
}
