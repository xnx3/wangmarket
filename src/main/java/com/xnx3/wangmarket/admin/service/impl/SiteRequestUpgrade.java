package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import com.xnx3.wangmarket.system.PublishUtil;

/** 由版本脚本在停止 Tomcat 前独立调用。classpath 中的 WEB-INF/classes 提供当前部署配置。 */
public final class SiteRequestUpgrade {
    private SiteRequestUpgrade() { }

    @FunctionalInterface
    interface Command {
        void run(String step, String command) throws Exception;
    }

    public static void main(String[] args) {
        try {
            if (args.length != 1) {
                throw new IllegalArgumentException("请传入本次发布的 site-request 下载地址");
            }
            // 下载和替换都在网站服务器执行，SSH 配置来自当前安装的 application.properties。
            Command command = PublishUtil.getConfig().type == PublishUtil.TYPE_SEO
                    ? (step, shell) -> SeparatedSitePublisher.runRemoteCommand(shell, step, null)
                    : SiteRequestUpgrade::local;
            upgrade(args[0], command);
        } catch (Exception e) {
            System.err.println("网站访问服务升级失败：" + e.getMessage());
            System.exit(1);
        }
    }

    private static void local(String step, String command) throws Exception {
        Process process = new ProcessBuilder("/bin/sh", "-c", command).inheritIO().start();
        int status = process.waitFor();
        if (status != 0) {
            throw new IOException(step + "失败，退出码 " + status);
        }
    }

    static void upgrade(String url, Command command) throws Exception {
        URI source = URI.create(url);
        if (source.getHost() == null || !("https".equalsIgnoreCase(source.getScheme())
                || "http".equalsIgnoreCase(source.getScheme()))) {
            throw new IllegalArgumentException("需要完整的 HTTP 或 HTTPS 下载地址");
        }
        String root = "cd /mnt/wangmarket && ";
        String temp = ".site-request-" + UUID.randomUUID();
        // 临时文件与正式程序在同一文件系统。启动中的进程始终使用完整的原文件。
        // 安装脚本为低端口设置文件能力。备份和恢复时用 cp -a 同时保留扩展属性。
        String quotedUrl = "'" + url.replace("'", "'\\''") + "'";
        try {
            command.run("下载新程序", root + "wget -nv --timeout=30 --tries=2 -O " + temp + " -- " + quotedUrl
                    + " && chmod 0755 " + temp + " && setcap cap_net_bind_service=+ep " + temp);
            command.run("备份当前程序", root + "cp -a site-request " + temp + ".bak && mv -f "
                    + temp + ".bak site-request.bak");
            command.run("替换程序", root + "mv -f " + temp + " site-request");
        } catch (Exception failed) {
            try {
                command.run("清理临时文件", root + "rm -f " + temp + " " + temp + ".bak");
            } catch (Exception cleanup) {
                System.err.println(cleanup.getMessage());
            }
            throw failed;
        }
        // 启动脚本检查实际二进制、配置端口及管理套接字，恢复后执行完全相同的检查。
        String restart = root + "./start-site-request.sh";
        try {
            command.run("启动并检查新程序", restart);
        } catch (Exception failed) {
            try {
                command.run("恢复原程序", root + "cp -a site-request.bak " + temp + " && mv -f " + temp + " site-request");
                command.run("启动并检查原程序", restart);
            } catch (Exception rollback) {
                throw new IOException(failed.getMessage() + "，恢复失败：" + rollback.getMessage(), failed);
            }
            throw new IOException(failed.getMessage() + "，已恢复原程序并通过运行检查", failed);
        }
    }
}
