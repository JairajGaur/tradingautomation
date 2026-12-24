package com.trading.option.execution;

import com.trading.option.OptionContractService;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

/** Read-only view of the current routing and session rules. Never exposes brokerage credentials. */
@RestController
@RequestMapping("/api/options/simulation")
final class OptionSessionPolicy {
    private final OptionContractService contracts;
    private final boolean brokerEnabled;
    private volatile OptionEngine.Rules rules;
    void update(OptionEngine.Rules value) { rules=value; }
    OptionSessionPolicy(Environment env,OptionContractService contracts) {
        this.contracts=contracts;
        brokerEnabled=env.getProperty("app.option-execution.enabled",Boolean.class,false);
        rules=read(env);
    }
    static OptionEngine.Rules read(Environment env) {
        String prefix="app.option-execution.";
        return OptionEngine.Rules.from(key->env.getProperty(prefix+key));
    }

    @GetMapping("/policy")
    Map<String,String> policy() {
        var rules=this.rules;
        var limits=rules.limits();
        boolean research=!brokerEnabled && !limits.paperGuardrails;
        var result=new java.util.LinkedHashMap<String,String>();
        result.put("mode",brokerEnabled?"BROKER":"PAPER");
        result.put("policy",research?"RESEARCH":"GUARDED");
        result.put("symbols",String.join(",",limits.symbols));
        result.put("nextDayEligible",String.join(",",limits.nextDay));
        result.put("setups",String.join(",",limits.setups));
        for(String side:java.util.List.of("call","put")) {
            var profile=side.equals("call")?limits.call:limits.put;
            result.put(side+"Mode",profile.mode);
            result.put(side+"Enabled",String.valueOf(profile.enabled()));
            result.put(side+"Setups",String.join(",",profile.setups));
            result.put(side+"OrbGate",String.valueOf(profile.rangeGate));
            result.put(side+"RangeGate",String.valueOf(profile.rangeGate));
            result.put(side+"OrbFade",String.valueOf(profile.orbFade));
            result.put(side+"OrbStMinutes",String.valueOf(profile.orbStMinutes));
            result.put(side+"OrbFadeStMinutes",String.valueOf(profile.orbFadeStMinutes));
            result.put(side+"RangeMinutes",String.valueOf(profile.rangeMinutes));
            result.put(side+"OrbFadeRangeMinutes",String.valueOf(profile.orbFadeRangeMinutes));
            result.put(side+"MinStockAdx",String.valueOf(profile.minStockAdx));
            result.put(side+"ContinuationStockGate",String.valueOf(profile.continuationStockGate));
            result.put(side+"ContinuationMethod",profile.continuationMethod);
            result.put(side+"ContinuationStAnchor",profile.continuationStAnchor);
            result.put(side+"ContinuationEstablishMinutes",String.valueOf(profile.continuationEstablishMinutes));
            result.put(side+"ContinuationPriceStructure",String.valueOf(profile.continuationPriceStructure));
            result.put(side+"ContinuationSwingWidth",String.valueOf(profile.continuationSwingWidth));
            result.put(side+"ContinuationSwingLookback",String.valueOf(profile.continuationSwingLookback));
            result.put(side+"OptionStrongConfirmation",String.valueOf(profile.optionStrongConfirmation));
            result.put(side+"OptionFlipStop",String.valueOf(profile.optionFlipStop));
            result.put(side+"OptionMaxInitialRiskPct",profile.optionMaxInitialRisk.movePointRight(2).toPlainString());
            result.put(side+"PaperFreshAddons",String.valueOf(profile.paperFreshAddons));
            result.put(side+"ReversalReentryAfterStop",String.valueOf(profile.reversalReentryAfterStop));
            result.put(side+"ReversalIntradayWickPullback",String.valueOf(profile.reversalIntradayWickPullback));
            result.put(side+"ReversalIntradayStart",profile.reversalIntradayStart.toString());
            result.put(side+"FreshCrossSeparationMinutes",String.valueOf(profile.freshCrossSeparationMinutes));
            result.put(side+"ReversalCrossSeparationMinutes",String.valueOf(profile.reversalCrossSeparationMinutes));
            result.put(side+"StockM1CrossoverConfirmation",String.valueOf(profile.stockM1CrossoverConfirmation));
            result.put(side+"StockM1ReversalNoRetest",String.valueOf(profile.stockM1ReversalNoRetest));
            result.put(side+"StockM1SwingWidth",String.valueOf(profile.stockM1SwingWidth));
            result.put(side+"StockM1SwingLookback",String.valueOf(profile.stockM1SwingLookback));
            result.put(side+"VolumeFilter",String.valueOf(profile.volumeFilter));
            result.put(side+"StockStDirection",String.valueOf(profile.stockStDirection));
            result.put(side+"StockStMinutes",String.valueOf(profile.stockStMinutes));
            result.put(side+"ContinuationFrames",profile.continuationFrames.toString());
            result.put(side+"ContinuationMinAgree",String.valueOf(profile.continuationAgreement));
            result.put(side+"ContinuationAdx",String.valueOf(profile.continuationAdx));
            result.put(side+"ContinuationStPeriod",String.valueOf(profile.continuationStPeriod));
            result.put(side+"ContinuationStFactor",profile.continuationStFactor.toPlainString());
            result.put(side+"ContinuationStSlope",String.valueOf(profile.continuationStSlope));
            result.put(side+"ContinuationMaxPullbackPct",profile.continuationMaxPullback.movePointRight(2).toPlainString());
        }
        result.put("orbGate",String.valueOf(limits.rangeGate));
        result.put("rangeGate",String.valueOf(limits.rangeGate));
        result.put("rangeMinutes",String.valueOf(limits.rangeMinutes));
        result.put("confirmationMinutes",String.valueOf(limits.confirmationMinutes));
        result.put("stLevels",String.valueOf(limits.levels));
        result.put("stExits",String.valueOf(limits.levelExits));
        result.put("stFrames",limits.frames.toString());
        result.put("minRewardRisk",limits.rewardRisk.toPlainString());
        result.put("externalClosures",String.valueOf(limits.reconcileExternal));
        result.put("start",limits.start.toString());
        result.put("roll",research?"OFF":rules.roll().toString());
        result.put("goal",research?"OFF":rules.goal().toPlainString());
        result.put("stopAfterTarget",research?"OFF":String.valueOf(limits.stopAfterTarget));
        result.put("maxDrawdown",research?"OFF":rules.maxDrawdown().toPlainString());
        result.put("maxPositions",research?"OFF":String.valueOf(limits.positions));
        result.put("contracts",String.valueOf(limits.contracts));
        result.put("sizeByRisk",String.valueOf(limits.sizeByRisk));
        result.put("maxHoldMinutes",research?"OFF":String.valueOf(limits.holdMinutes));
        result.put("minStockAdx",String.valueOf(limits.minStockAdx));
        result.put("requireNewFlipAfterLoss",String.valueOf(limits.requireNewFlipAfterLoss));
        result.put("autoDistance",String.valueOf(!research && limits.autoDistance));
        String cutoff="CLOSE_MINUS_"+limits.paperExitMinutes+"M";
        result.put("end",research?cutoff:rules.end().toString());
        result.put("exit",research?cutoff:rules.exit().toString());
        return result;
    }
    @GetMapping("/next")
    Map<String,String> next(@RequestParam String root) {
        if(!rules.limits().symbols.contains(root)) throw new IllegalArgumentException("Unknown underlying");
        var from=LocalDate.now(ZoneId.of("America/New_York")).plusDays(1);
        return Map.of("root",root,"from",from.toString(),"expiry",contracts.resolveExpiry(root,from).toString());
    }
}
