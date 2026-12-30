package com.xnx3.wangmarket.plugin.ssl.entity;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.Id;
import javax.persistence.Index;
import javax.persistence.Table;

/**
 * 每个规范化域名一条任务。时间统一为 Unix 秒，0 表示尚未签发。
 * 站点编号 0 只用于公共入口。与原站解绑时保留有效期，供重新验证后复用。
 * 私钥和 ACME 账号材料只保存在私有目录，管理页通过字段白名单查询。
 */
@Entity
@Table(name = "plugin_ssl", indexes = {
    @Index(name = "ssl_due", columnList = "retrytime"),
    @Index(name = "ssl_expiry", columnList = "expiretime"),
    @Index(name = "ssl_site", columnList = "siteid")
})
public class SslCertificate {
    @Id
    @Column(length = 253)
    public String domain;
    public int siteid;
    @Column(length = 16)
    public String type;
    @Column(length = 16)
    public String status;
    public long applytime;
    public long expiretime;
    public long retrytime;
    public int failcount;
    @Column(length = 500)
    public String errorinfo;
}
