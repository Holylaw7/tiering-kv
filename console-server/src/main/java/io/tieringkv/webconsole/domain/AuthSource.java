package io.tieringkv.webconsole.domain;

/** 用户身份来源：LOCAL（本地口令）/ OIDC（外部身份提供商单点登录）。 */
public enum AuthSource {
    LOCAL,
    OIDC
}
