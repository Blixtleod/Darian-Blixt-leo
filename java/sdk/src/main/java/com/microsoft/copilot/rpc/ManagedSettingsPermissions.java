/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/
package com.microsoft.copilot.rpc;

import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Enterprise permission policy injected by an SDK host at session startup.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ManagedSettingsPermissions {
    @JsonIgnore
    private String disableBypassPermissionsMode;

    @JsonIgnore
    private Boolean disableBypassPermissionsModeBoolean;

    @JsonProperty("disableAssistedPermissionsMode")
    private Boolean disableAssistedPermissionsMode;

    @JsonProperty("deny")
    private List<String> deny;

    @JsonProperty("ask")
    private List<String> ask;

    @JsonProperty("allow")
    private List<String> allow;

    @JsonProperty("limitTo")
    private List<String> limitTo;

    /**
     * @return the legacy string bypass-permissions policy, or {@code null} when
     *         unset or configured as a boolean
     */
    @JsonIgnore
    public String getDisableBypassPermissionsMode() {
        return disableBypassPermissionsMode;
    }

    /**
     * Restricts bypass/allow-all permission modes using a legacy string value. See
     * {@link DisableBypassPermissionsModes} for known values. Newer values are
     * forwarded unchanged so runtime policies remain fail-closed.
     *
     * @param value
     *            bypass-permissions policy string
     * @return this policy
     */
    @JsonIgnore
    public ManagedSettingsPermissions setDisableBypassPermissionsMode(String value) {
        this.disableBypassPermissionsMode = value;
        this.disableBypassPermissionsModeBoolean = null;
        return this;
    }

    /**
     * @return the boolean default bypass restriction, or {@code null} when unset or
     *         configured as a legacy string
     */
    @JsonIgnore
    public Boolean getDisableBypassPermissionsModeBoolean() {
        return disableBypassPermissionsModeBoolean;
    }

    /**
     * Sets the boolean default bypass restriction: {@code true} prevents bypass;
     * {@code false} imposes no default restriction. The {@code sandbox.permissions}
     * override can replace this layer's default. Pass {@code null} to
     * {@link #setDisableBypassPermissionsMode(String)} to clear.
     *
     * @param value
     *            boolean bypass restriction
     * @return this policy
     */
    @JsonIgnore
    public ManagedSettingsPermissions setDisableBypassPermissionsMode(boolean value) {
        this.disableBypassPermissionsModeBoolean = value;
        this.disableBypassPermissionsMode = null;
        return this;
    }

    @JsonGetter("disableBypassPermissionsMode")
    Object getDisableBypassPermissionsModeWire() {
        return disableBypassPermissionsModeBoolean != null
                ? disableBypassPermissionsModeBoolean
                : disableBypassPermissionsMode;
    }

    @JsonSetter("disableBypassPermissionsMode")
    void setDisableBypassPermissionsModeWire(JsonNode value) {
        if (value == null || value.isNull()) {
            this.disableBypassPermissionsMode = null;
            this.disableBypassPermissionsModeBoolean = null;
        } else if (value.isBoolean()) {
            this.disableBypassPermissionsModeBoolean = value.booleanValue();
            this.disableBypassPermissionsMode = null;
        } else if (value.isTextual()) {
            this.disableBypassPermissionsMode = value.textValue();
            this.disableBypassPermissionsModeBoolean = null;
        } else {
            throw new IllegalArgumentException("disableBypassPermissionsMode must be a boolean or string");
        }
    }

    /**
     * @return whether Assisted Permissions are disabled, or {@code null} when unset
     */
    public Boolean getDisableAssistedPermissionsMode() {
        return disableAssistedPermissionsMode;
    }

    /**
     * Prevents Assisted Permissions from being activated when true.
     *
     * @param value
     *            whether Assisted Permissions are disabled
     * @return this policy
     */
    public ManagedSettingsPermissions setDisableAssistedPermissionsMode(Boolean value) {
        this.disableAssistedPermissionsMode = value;
        return this;
    }

    /** @return rules that deny matching operations, or {@code null} when unset */
    public List<String> getDeny() {
        return deny;
    }

    /**
     * @param rules
     *            deny rules
     * @return this policy
     */
    public ManagedSettingsPermissions setDeny(List<String> rules) {
        this.deny = rules == null ? null : new ArrayList<>(rules);
        return this;
    }

    /** @return rules that require approval, or {@code null} when unset */
    public List<String> getAsk() {
        return ask;
    }

    /**
     * @param rules
     *            ask rules
     * @return this policy
     */
    public ManagedSettingsPermissions setAsk(List<String> rules) {
        this.ask = rules == null ? null : new ArrayList<>(rules);
        return this;
    }

    /** @return rules that allow matching operations, or {@code null} when unset */
    public List<String> getAllow() {
        return allow;
    }

    /**
     * @param rules
     *            allow rules
     * @return this policy
     */
    public ManagedSettingsPermissions setAllow(List<String> rules) {
        this.allow = rules == null ? null : new ArrayList<>(rules);
        return this;
    }

    /**
     * @return the closed-world host boundary, or {@code null} when unset
     */
    public List<String> getLimitTo() {
        return limitTo;
    }

    /**
     * Every network request must match this list, and multiple managed layers
     * intersect their lists. A present empty list denies all hosts.
     *
     * @param rules
     *            host-only {@code Domain(hostname)}, {@code Domain(IP)}, or
     *            {@code Domain(*.example.com)} boundary rules
     * @return this policy
     */
    public ManagedSettingsPermissions setLimitTo(List<String> rules) {
        this.limitTo = rules == null ? null : new ArrayList<>(rules);
        return this;
    }
}
