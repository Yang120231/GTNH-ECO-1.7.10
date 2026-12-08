package cn.dancingsnow.neoecoae.platform.ae2.crafting.confirm;

import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import appeng.api.networking.security.PlayerSource;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingSubmitErrorCode;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.CraftingSubmitResult;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingPlan;
import cn.dancingsnow.neoecoae.platform.ae2.crafting.ICraftingSubmitResult;
import cn.dancingsnow.neoecoae.platform.ae2.key.GenericStack;
import cn.dancingsnow.neoecoae.platform.forge.PlanningSettings;

/** One player submission: AE2 only returns a link, but the ECO CPU knows why it declined the exact plan. */
public final class ConfirmSubmitSource extends PlayerSource {

    private static final Logger LOG = LogManager.getLogger(ConfirmSubmitSource.class);
    private final @Nullable ICraftingPlan plan;
    private final @Nullable UUID traceId;
    @Nullable
    ICraftingSubmitResult receipt;

    ConfirmSubmitSource(PlayerSource source, @Nullable ICraftingPlan plan) {
        super(source.player, source.via);
        this.plan = plan;
        this.traceId = PlanningSettings.Crafting.ecoCraftSubmissionDebug ? UUID.randomUUID() : null;
    }

    public void record(ICraftingPlan submitted, ICraftingSubmitResult result) {
        if (plan == null || submitted == plan) receipt = result;
        if (tracing()) trace("eco-admission", result);
    }

    public void recordMissing(GenericStack missing) {
        receipt = CraftingSubmitResult.missingIngredient(missing);
        if (tracing()) trace("stock-shortfall", missing);
    }

    public boolean tracing() {
        return traceId != null;
    }

    public void trace(String stage, Object detail) {
        if (traceId != null) LOG.info("[ECO-CRAFT-SUBMIT] id={} stage={} {}", traceId, stage, detail);
    }

    public boolean hasAdmissionDecision(ICraftingPlan submitted) {
        return submitted == plan && receipt != null
            && (receipt.successful() || receipt.errorCode() == CraftingSubmitErrorCode.MISSING_INGREDIENT);
    }
}
