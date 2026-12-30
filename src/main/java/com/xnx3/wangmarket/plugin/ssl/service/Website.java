package com.xnx3.wangmarket.plugin.ssl.service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jcraft.jsch.JSchException;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/** 同机和 SSH 共用本机管理命令。域名不能进入 shell，密钥不能进入日志、参数或管理页。 */
class Website {
    private static final ObjectMapper JSON = new ObjectMapper();

    JsonNode status() throws IOException, InterruptedException {
        return JSON.readTree(send(command("status", null)));
    }

    void challenge(SslCertificate target, String token, String value) throws IOException, InterruptedException {
        Map<String, Object> action = command("challenge", target);
        action.put("token", token);
        action.put("value", value);
        send(action);
    }

    void install(SslCertificate target, String key, String chain, long expires) throws IOException, InterruptedException {
        Map<String, Object> action = command("install", target);
        action.put("key", key);
        action.put("chain", chain);
        action.put("expires", expires);
        send(action);
    }

    void remove(SslCertificate target) throws IOException, InterruptedException {
        send(command("remove", target));
    }

    private static Map<String, Object> command(String operation, SslCertificate target) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("action", operation);
        if (target != null) {
            message.put("domain", target.domain);
            message.put("id", target.siteid);
        }
        return message;
    }

    String send(Map<String, Object> message) throws IOException, InterruptedException {
        try {
            return SeoDomainBinding.ssl(JSON.writeValueAsBytes(message));
        } catch (JSchException e) {
            throw new IOException("无法连接网站访问服务器", e);
        }
    }
}
