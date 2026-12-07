/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot.rpc;

import com.microsoft.copilot.CopilotExperimental;
import com.microsoft.copilot.generated.rpc.FusionTier;

/**
 * Optional settings for a model switch.
 * <p>
 * All setter methods return {@code this} for method chaining. {@code model} is
 * required. Every other option is optional; an unset option leaves the
 * corresponding session state unchanged.
 *
 * <pre>{@code
 * session.setModel(new SetModelOptions().setModel("auto").setAutoTier(AutoTier.INTELLIGENCE)).get();
 * }</pre>
 *
 * @since 1.6.0
 */
public class SetModelOptions {

    private String model;

    private String reasoningEffort;

    private boolean reasoningEffortSet;

    private String reasoningSummary;

    private String contextTier;

    private ModelCapabilitiesOverride modelCapabilities;

    private AutoTier autoTier;

    private boolean resetAutoTier;

    private FusionTier fusionTier;

    private String compactionDecision;

    /**
     * Gets the explicit context window tier for the target model.
     *
     * @return the tier, or {@code null} if not specified
     */
    public String getContextTier() {
        return contextTier;
    }

    /**
     * Selects a context window tier for a model that supports it.
     *
     * @param contextTier
     *            the tier, such as {@code "long_context"}, or {@code null} to omit
     *            the option
     * @return this options instance for chaining
     */
    public SetModelOptions setContextTier(String contextTier) {
        this.contextTier = contextTier;
        return this;
    }

    /**
     * Gets the target model ID.
     *
     * @return the model ID, or {@code null} when none has been set
     */
    public String getModel() {
        return model;
    }

    /**
     * Sets the model to switch to. This option is required.
     *
     * @param model
     *            the model ID (e.g., {@code "gpt-5.4"} or {@code "auto"})
     * @return this options object for method chaining
     */
    public SetModelOptions setModel(String model) {
        this.model = model;
        return this;
    }

    /**
     * Gets the reasoning effort level.
     *
     * @return the reasoning effort level, or {@code null} when none was set or when
     *         {@code null} was set to restore the default;
     *         {@link #hasReasoningEffort()} tells the two apart
     */
    public String getReasoningEffort() {
        return reasoningEffort;
    }

    /**
     * Gets whether a reasoning effort override or reset was explicitly requested.
     *
     * @return {@code true} when {@link #setReasoningEffort(String)} was called,
     *         including with {@code null} to restore the default
     * @since 2.0.0
     */
    public boolean hasReasoningEffort() {
        return reasoningEffortSet;
    }

    /**
     * Sets the reasoning effort level.
     *
     * @param reasoningEffort
     *            reasoning effort level (e.g., {@code "low"}, {@code "medium"},
     *            {@code "high"}, {@code "xhigh"}, {@code "max"}); {@code null} to
     *            use the default
     * @return this options object for method chaining
     */
    public SetModelOptions setReasoningEffort(String reasoningEffort) {
        this.reasoningEffort = reasoningEffort;
        this.reasoningEffortSet = true;
        return this;
    }

    /**
     * Gets the reasoning summary mode.
     *
     * @return the reasoning summary mode, or {@code null} to keep the session's
     *         current mode
     */
    public String getReasoningSummary() {
        return reasoningSummary;
    }

    /**
     * Sets the reasoning summary mode.
     *
     * @param reasoningSummary
     *            reasoning summary mode ({@code "none"}, {@code "concise"}, or
     *            {@code "detailed"}); {@code null} to keep the session's current
     *            mode
     * @return this options object for method chaining
     */
    public SetModelOptions setReasoningSummary(String reasoningSummary) {
        this.reasoningSummary = reasoningSummary;
        return this;
    }

    /**
     * Gets the model capability overrides.
     *
     * @return the capability overrides, or {@code null} to use runtime defaults
     */
    public ModelCapabilitiesOverride getModelCapabilities() {
        return modelCapabilities;
    }

    /**
     * Sets per-property overrides for model capabilities.
     *
     * @param modelCapabilities
     *            the capability overrides; {@code null} to use runtime defaults
     * @return this options object for method chaining
     */
    public SetModelOptions setModelCapabilities(ModelCapabilitiesOverride modelCapabilities) {
        this.modelCapabilities = modelCapabilities;
        return this;
    }

    /**
     * Gets the requested Auto routing preference.
     *
     * @return the requested tier, or {@code null} when no tier was requested
     */
    @CopilotExperimental
    public AutoTier getAutoTier() {
        return autoTier;
    }

    /**
     * Requests an Auto routing preference alongside the model switch.
     * <p>
     * The runtime records the request and commits it only when a later user turn
     * using the {@code auto} model successfully obtains a usable model from the
     * provider. Use {@link #setResetAutoTier(boolean)} to return to the provider's
     * default Auto routing instead.
     * <p>
     * For Copilot Fusion, prefer {@link #setFusionTier(FusionTier)}. The
     * {@code balance}, {@code hydrafusion} and {@code hydrafusion-max} identifiers
     * it replaces remain accepted but are deprecated.
     *
     * @param autoTier
     *            the routing preference to request; {@code null} to leave the
     *            current preference unchanged
     * @return this options object for method chaining
     */
    @CopilotExperimental
    public SetModelOptions setAutoTier(AutoTier autoTier) {
        this.autoTier = autoTier;
        return this;
    }

    /**
     * Gets whether the request returns to provider-default Auto routing.
     *
     * @return {@code true} when the request clears the Auto routing preference
     */
    @CopilotExperimental
    public boolean isResetAutoTier() {
        return resetAutoTier;
    }

    /**
     * Requests a return to the provider's default Auto routing.
     * <p>
     * This differs from leaving {@link #setAutoTier(AutoTier)} unset, which keeps
     * the current preference. It cannot be combined with an explicit tier.
     *
     * @param resetAutoTier
     *            {@code true} to return to provider-default Auto routing
     * @return this options object for method chaining
     */
    @CopilotExperimental
    public SetModelOptions setResetAutoTier(boolean resetAutoTier) {
        this.resetAutoTier = resetAutoTier;
        return this;
    }

    /**
     * Gets the requested Copilot Fusion tier.
     *
     * @return the requested Fusion tier, or {@code null} when none was requested
     */
    @CopilotExperimental
    public FusionTier getFusionTier() {
        return fusionTier;
    }

    /**
     * Requests a Copilot Fusion tier alongside switching to the {@code fusion} or
     * {@code auto} model, matching the CLI's {@code --fusion-tier}.
     * <p>
     * The runtime resolves the tier to the Auto routing preference it stands for
     * and stages it exactly like {@link #setAutoTier(AutoTier)}. It cannot be
     * combined with an explicit Auto tier or {@link #setResetAutoTier(boolean)}.
     *
     * @param fusionTier
     *            the Fusion tier to request; {@code null} to leave the current
     *            preference unchanged
     * @return this options object for method chaining
     */
    @CopilotExperimental
    public SetModelOptions setFusionTier(FusionTier fusionTier) {
        this.fusionTier = fusionTier;
        return this;
    }

    /**
     * Gets the answer to a model-switch compaction confirmation.
     *
     * @return {@code "compact"}, {@code "cancel"}, or {@code null} when no decision
     *         has been set
     * @since 2.0.0
     */
    public String getCompactionDecision() {
        return compactionDecision;
    }

    /**
     * Answers a compaction confirmation that
     * {@link com.microsoft.copilot.CopilotSession#switchModel(SetModelOptions)}
     * reported.
     * <p>
     * {@code "compact"} compacts the conversation and switches; {@code "cancel"}
     * keeps the current model and conversation. When it is unset, a switch that
     * needs compaction returns a {@code confirmation_required} result and changes
     * nothing, except in a session created without {@code interactiveUser} set to
     * {@code true} whose conversation holds a native compaction item the new model
     * cannot read: there an unset decision counts as {@code "compact"}, so the
     * switch rewrites that item as a text summary, which takes one extra model
     * request, and is applied. Set {@code "cancel"} to leave such a session
     * unchanged without that request.
     *
     * @param compactionDecision
     *            {@code "compact"} or {@code "cancel"}; {@code null} to leave the
     *            decision to the runtime as described above
     * @return this options object for method chaining
     * @since 2.0.0
     */
    public SetModelOptions setCompactionDecision(String compactionDecision) {
        this.compactionDecision = compactionDecision;
        return this;
    }
}
