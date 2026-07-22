package com.hhh.url.shorter_url.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Duration;
import java.time.LocalDateTime;

@Getter
@Setter
@Entity
@Table(name = "urls")
public class Url extends BaseEntity {

    private static final Duration DEFAULT_EXPIRY = Duration.ofDays(5);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", updatable = false, nullable = false)
    private long id;

    @Column(name = "short_code")
    private String shortCode;

    @Column(name = "domain", nullable = false)
    private String domain;

    @Column(name = "original_url", nullable = false, columnDefinition = "TEXT")
    private String originalUrl;

    @Column(name = "expired_at")
    private LocalDateTime expiredAt;

    @Column(name = "custom_alias", length = 100)
    private String customAlias;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "tags", columnDefinition = "TEXT")
    private String tags;

    public static Url createNew(String originalUrl, String domain, String description, String tags, String customAlias) {
        Url url = new Url();
        url.originalUrl = originalUrl;
        url.domain = domain;
        url.expiredAt = LocalDateTime.now().plus(DEFAULT_EXPIRY);
        url.description = description;
        url.customAlias = customAlias;
        url.tags = tags;
        if (customAlias != null && !customAlias.isBlank()) {
            url.shortCode = customAlias;
        }
        return url;
    }

    public boolean isExpired() {
        return expiredAt != null && expiredAt.isBefore(LocalDateTime.now());
    }

    public void renewExpiry() {
        this.expiredAt = LocalDateTime.now().plus(DEFAULT_EXPIRY);
    }
}
