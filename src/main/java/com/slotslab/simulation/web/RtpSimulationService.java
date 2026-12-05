package com.slotslab.simulation.web;

import com.slotslab.simulation.config.ReelSetChance;
import com.slotslab.simulation.config.ScattersIntervalSet;
import com.slotslab.simulation.config.ScattersPaytableEntry;
import com.slotslab.simulation.config.SymbolConfig;
import com.slotslab.simulation.config.SymbolTable;
import com.slotslab.simulation.config.SymbolType;
import com.slotslab.simulation.config.WildMultiplierAggregation;
import com.slotslab.simulation.eval.ScattersEvaluator;
import com.slotslab.simulation.stats.ComboKey;
import com.slotslab.simulation.stats.ComboStats;
import com.slotslab.simulation.stats.MedianTracker;
import com.slotslab.simulation.stats.SpinStats;
import com.slotslab.simulation.strategy.PayoutStrategy;
import com.slotslab.simulation.strategy.PayoutStrategyFactory;
import com.slotslab.simulation.strategy.PayoutStrategyType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@Service
public class RtpSimulationService {

    private static final Logger log = LoggerFactory.getLogger(RtpSimulationService.class);

    public RtpResult simulate(RtpRequest req) {
        validate(req);

        long start = System.nanoTime();

        int setCount = req.reelSets().size();
        int screenWidth  = req.screenWidth();
        int screenHeight = req.screenHeight();

        int[][][] reels = new int[setCount][screenWidth][];
        int[][] reelLengths = new int[setCount][screenWidth];
        for (int s = 0; s < setCount; s++) {
            List<List<Integer>> rs = req.reelSets().get(s).reelSet();
            for (int r = 0; r < screenWidth; r++) {
                List<Integer> reel = rs.get(r);
                int[] arr = new int[reel.size()];
                for (int p = 0; p < reel.size(); p++) arr[p] = reel.get(p);
                reels[s][r] = arr;
                reelLengths[s][r] = arr.length;
            }
        }

        int[][] lines = (req.lineDefinitions() != null ? req.lineDefinitions() : List.<List<Integer>>of()).stream()
                .map(l -> l.stream().mapToInt(Integer::intValue).toArray())
                .toArray(int[][]::new);

        double[] cumulativeChances = buildCumulative(req.reelSetChances());

        double[][][] megawaysCumHeights = buildMegawaysCumHeights(req);

        SymbolTable symbols = new SymbolTable(req.symbols());
        PayoutStrategy strategy = PayoutStrategyFactory.create(req.strategy());
        int minMatch = req.minMatch();
        double betSize = req.betSize();

        int N = req.threadCount();
        long totalSpins = req.spins();

        try (ExecutorService executor = Executors.newFixedThreadPool(N)) {
            List<Future<SpinStats>> futures = new ArrayList<>(N);

            long base      = totalSpins / N;
            long remainder = totalSpins % N;

            for (int i = 0; i < N; i++) {
                long workerSpins = base + (i < remainder ? 1 : 0);
                futures.add(executor.submit(new RtpWorker(
                        workerSpins, reels, reelLengths, cumulativeChances,
                        screenWidth, screenHeight, minMatch, symbols, strategy, lines,
                        req.contactsIntervalSets(), req.adjacencyOffsets(), megawaysCumHeights)));
            }

            double grandWin = 0.0;
            double grandMaxWin = 0.0;
            double grandSumSquared = 0.0;
            long grandHits = 0;
            MedianTracker globalMedian = new MedianTracker();
            Map<ComboKey, Long>   globalHits = new HashMap<>();
            Map<ComboKey, Double> globalPays = new HashMap<>();

            for (int i = 0; i < N; i++) {
                SpinStats s = futures.get(i).get();
                log.info("RTP worker {} done", i);
                grandWin       += s.totalWin();
                grandSumSquared += s.sumSquaredWin();
                grandHits      += s.hitCount();
                if (s.maxWin() > grandMaxWin) grandMaxWin = s.maxWin();
                globalMedian.merge(s.medianTracker());
                s.hitCounts().forEach((k, v) -> globalHits.merge(k, v[0], Long::sum));
                s.payouts().forEach((k, v)    -> globalPays.merge(k, v[0], Double::sum));
            }

            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            double rtp = grandWin / totalSpins * 100.0;
            double avgWinPerSpin = grandWin / totalSpins * betSize;
            double avgWin = grandHits > 0 ? (grandWin / grandHits) * betSize : 0.0;
            double maxWin = grandMaxWin;
            double variance = (grandSumSquared / totalSpins) - Math.pow(grandWin / totalSpins, 2);
            double stdDev = Math.sqrt(Math.max(0, variance)) * betSize;
            double medianWin = globalMedian.median() * betSize;

            double volatilityIndex = avgWinPerSpin > 0 ? stdDev / avgWinPerSpin : 0.0;
            String volatilityLabel = volatilityIndex < 2.0 ? "Low"
                    : volatilityIndex < 5.0 ? "Medium"
                    : volatilityIndex < 10.0 ? "High"
                    : "Extreme";

            double hitRatePct = grandHits * 100.0 / totalSpins;

            log.info("RTP done — spins={} rtp={}% avgWin={} stdDev={} volatility={} hitRate={}% elapsedMs={}",
                    totalSpins, String.format("%.4f", rtp),
                    String.format("%.4f", avgWin), String.format("%.4f", stdDev),
                    volatilityLabel, String.format("%.2f", hitRatePct), elapsedMs);

            boolean isContacts = req.strategy() == PayoutStrategyType.SCATTERS
                    || req.strategy() == PayoutStrategyType.CLUSTERS;
            List<ComboStats> comboBreakdown = new ArrayList<>(globalHits.size());
            globalHits.forEach((k, hits) -> {
                double pay = globalPays.getOrDefault(k, 0.0);
                String label = null;
                if (isContacts && req.contactsIntervalSets() != null) {
                    SymbolConfig symCfg = symbols.get(k.symbolId());
                    String setName = symCfg != null ? symCfg.contactsIntervalSetName() : null;
                    List<ScattersPaytableEntry> intervals = ScattersEvaluator.resolveSet(req.contactsIntervalSets(), setName);
                    int idx = k.matchCount();
                    if (idx >= 0 && idx < intervals.size()) {
                        ScattersPaytableEntry e = intervals.get(idx);
                        label = e.from() == e.to() ? String.valueOf(e.from()) : e.from() + "–" + e.to();
                    }
                }
                comboBreakdown.add(new ComboStats(k.symbolId(), k.matchCount(), label, hits, pay));
            });
            comboBreakdown.sort(Comparator.comparingDouble(ComboStats::totalPayout).reversed());

            return new RtpResult(rtp, totalSpins, elapsedMs, betSize,
                    avgWin, medianWin, maxWin, stdDev, volatilityIndex, volatilityLabel, hitRatePct,
                    comboBreakdown);

        } catch (Exception e) {
            throw new RuntimeException("RTP simulation failed: " + e.getMessage(), e);
        }
    }

    static void validateContactsIntervalSets(List<ScattersIntervalSet> sets, int minMatch, int maxMatch) {
        if (sets == null || sets.isEmpty())
            throw new IllegalArgumentException("contactsIntervalSets is required for SCATTERS strategy");
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int si = 0; si < sets.size(); si++) {
            ScattersIntervalSet set = sets.get(si);
            if (set.name() == null || set.name().isBlank())
                throw new IllegalArgumentException("contactsIntervalSets[" + si + "]: name must not be blank");
            if (!names.add(set.name()))
                throw new IllegalArgumentException("Duplicate interval set name: '" + set.name() + "'");
            List<ScattersPaytableEntry> intervals = set.intervals();
            if (intervals == null || intervals.isEmpty())
                throw new IllegalArgumentException("Interval set '" + set.name() + "' must have at least one interval");
            for (int i = 0; i < intervals.size(); i++) {
                ScattersPaytableEntry e = intervals.get(i);
                if (e.from() > e.to())
                    throw new IllegalArgumentException("Interval set '" + set.name() + "'[" + i + "]: from (" + e.from() + ") > to (" + e.to() + ")");
                if (e.from() < minMatch)
                    throw new IllegalArgumentException("Interval set '" + set.name() + "'[" + i + "]: from (" + e.from() + ") < minMatch (" + minMatch + ")");
                if (e.to() > maxMatch)
                    throw new IllegalArgumentException("Interval set '" + set.name() + "'[" + i + "]: to (" + e.to() + ") > maxMatch (" + maxMatch + ")");
            }
            for (int i = 0; i < intervals.size(); i++) {
                for (int j = i + 1; j < intervals.size(); j++) {
                    ScattersPaytableEntry a = intervals.get(i), b = intervals.get(j);
                    if (a.from() <= b.to() && b.from() <= a.to())
                        throw new IllegalArgumentException("Interval set '" + set.name() + "': entries " + i + " and " + j
                                + " overlap: [" + a.from() + "," + a.to() + "] vs [" + b.from() + "," + b.to() + "]");
                }
            }
        }
    }

    private double[] buildCumulative(List<ReelSetChance> chances) {
        double total = chances.stream().mapToDouble(ReelSetChance::chance).sum();
        double[] cum = new double[chances.size()];
        double acc = 0.0;
        for (int i = 0; i < chances.size(); i++) {
            acc += chances.get(i).chance() / total;
            cum[i] = acc;
        }
        cum[cum.length - 1] = 1.0;
        return cum;
    }

    private double[][][] buildMegawaysCumHeights(RtpRequest req) {
        if (req.strategy() != PayoutStrategyType.MEGAWAYS) return null;
        int setCount = req.reelSets().size();
        int sw = req.screenWidth();
        double[][][] result = new double[setCount][sw][];
        List<List<List<Double>>> raw = req.megawaysReelHeightChances();
        for (int s = 0; s < setCount; s++) {
            for (int r = 0; r < sw; r++) {
                double[] probs = null;
                if (raw != null && s < raw.size() && raw.get(s) != null
                        && r < raw.get(s).size() && raw.get(s).get(r) != null) {
                    List<Double> p = raw.get(s).get(r);
                    if (p.size() == 6) {
                        probs = p.stream().mapToDouble(Double::doubleValue).toArray();
                    }
                }
                if (probs == null) {
                    // default uniform distribution across heights 2..7
                    probs = new double[]{1, 1, 1, 1, 1, 1};
                }
                double total = 0;
                for (double v : probs) total += v;
                double[] cum = new double[6];
                double acc = 0;
                for (int i = 0; i < 6; i++) {
                    acc += probs[i] / total;
                    cum[i] = acc;
                }
                cum[5] = 1.0;
                result[s][r] = cum;
            }
        }
        return result;
    }

    private void validate(RtpRequest req) {
        if (req.reelSets() == null || req.reelSets().isEmpty())
            throw new IllegalArgumentException("No reel sets provided");
        if (req.symbols() == null || req.symbols().isEmpty())
            throw new IllegalArgumentException("No symbol configuration provided");
        if (req.reelSetChances() == null || req.reelSetChances().size() != req.reelSets().size())
            throw new IllegalArgumentException("reelSetChances must have one entry per reel set");

        int setCount = req.reelSets().size();
        int sw = req.screenWidth();
        int sh = req.screenHeight();

        if (sw < 1) throw new IllegalArgumentException("screenWidth must be >= 1");
        if (sh < 1) throw new IllegalArgumentException("screenHeight must be >= 1");
        if (req.minMatch() < 1) throw new IllegalArgumentException("minMatch must be >= 1");
        boolean isScreenWideStrategy = req.strategy() == PayoutStrategyType.SCATTERS
                || req.strategy() == PayoutStrategyType.CLUSTERS;
        if (!isScreenWideStrategy && req.minMatch() > sw)
            throw new IllegalArgumentException("minMatch (" + req.minMatch() + ") cannot exceed screenWidth (" + sw + ")");

        double bet = req.betSize();
        if (bet < 0.1 || bet > 200.0)
            throw new IllegalArgumentException("betSize must be between 0.1 and 200.0");
        if (Math.abs(Math.round(bet * 10) - bet * 10) > 0.001)
            throw new IllegalArgumentException("betSize must be divisible by 0.1");

        for (int s = 0; s < setCount; s++) {
            List<List<Integer>> rs = req.reelSets().get(s).reelSet();
            if (rs.size() < sw)
                throw new IllegalArgumentException("Reel set " + s + " has fewer reels (" + rs.size() + ") than screenWidth (" + sw + ")");
            for (int r = 0; r < sw; r++) {
                if (rs.get(r).isEmpty())
                    throw new IllegalArgumentException("Reel set " + s + " reel " + r + " is empty");
            }
        }

        boolean needsNoLineDefs = req.strategy() == PayoutStrategyType.WAYS
                || req.strategy() == PayoutStrategyType.MEGAWAYS
                || req.strategy() == PayoutStrategyType.SCATTERS
                || req.strategy() == PayoutStrategyType.CLUSTERS;

        if (!needsNoLineDefs &&
                (req.lineDefinitions() == null || req.lineDefinitions().isEmpty()))
            throw new IllegalArgumentException("At least one line definition is required");
        if (!needsNoLineDefs) {
            for (int li = 0; li < req.lineDefinitions().size(); li++) {
                List<Integer> line = req.lineDefinitions().get(li);
                if (line.size() != sw)
                    throw new IllegalArgumentException("Line " + li + " must have exactly " + sw + " positions (one per reel), got " + line.size());
                for (int ri = 0; ri < line.size(); ri++) {
                    int pos = line.get(ri);
                    if (pos < 0 || pos >= sh)
                        throw new IllegalArgumentException("Line " + li + " reel " + ri + ": position " + pos + " out of range [0," + (sh-1) + "]");
                }
            }
            var seen = new java.util.HashSet<List<Integer>>();
            for (int li = 0; li < req.lineDefinitions().size(); li++) {
                if (!seen.add(req.lineDefinitions().get(li)))
                    throw new IllegalArgumentException("Duplicate line definition at index " + li);
            }
        }

        if (req.threadCount() < 1 || req.threadCount() > 8)
            throw new IllegalArgumentException("threadCount must be between 1 and 8");
        if (req.spins() <= 0)
            throw new IllegalArgumentException("spins must be positive");

        double chanceSum = 0.0;
        for (ReelSetChance c : req.reelSetChances()) {
            if (c.chance() < 0)
                throw new IllegalArgumentException("Reel set chance cannot be negative");
            chanceSum += c.chance();
        }
        if (Math.abs(chanceSum - 100.0) > 0.05)
            throw new IllegalArgumentException(
                    "Reel set chances must sum to 100.0% (got " + String.format("%.1f", chanceSum) + ")");

        if (req.strategy() == PayoutStrategyType.WAYS || req.strategy() == PayoutStrategyType.MEGAWAYS) {
            for (SymbolConfig sym : req.symbols()) {
                if (sym.type() == SymbolType.WILD && sym.wildAggregation() != WildMultiplierAggregation.NONE)
                    throw new IllegalArgumentException(
                            req.strategy() + " strategy does not support wild multipliers — symbol " + sym.symbolId() + " must use wildAggregation=NONE");
            }
        }

        if (req.strategy() == PayoutStrategyType.SCATTERS) {
            validateContactsIntervalSets(req.contactsIntervalSets(), req.minMatch(), sw * sh);
        }

        if (req.strategy() == PayoutStrategyType.CLUSTERS) {
            validateContactsIntervalSets(req.contactsIntervalSets(), req.minMatch(), sw * sh);
        }

        for (SymbolConfig sym : req.symbols()) {
            if (sym.type() == SymbolType.NORMAL || sym.type() == SymbolType.WILD) {
                if (sym.paytable() != null && sym.paytable().stream().anyMatch(v -> v == null || v < 0))
                    throw new IllegalArgumentException("Symbol " + sym.symbolId() + " paytable contains invalid values");
                if (sym.paytable() != null && sym.paytable().stream().anyMatch(v -> v != null && Math.abs(Math.round(v * 10) - v * 10) > 0.0001))
                    throw new IllegalArgumentException("Symbol " + sym.symbolId() + " paytable values must be multiples of 0.1 (min bet)");
                if (sym.paytable() != null && !sym.paytable().isEmpty()) {
                    int required;
                    String requiredDesc;
                    if (req.strategy() == PayoutStrategyType.SCATTERS && req.contactsIntervalSets() != null
                            || req.strategy() == PayoutStrategyType.CLUSTERS && req.contactsIntervalSets() != null) {
                        String setName = sym.contactsIntervalSetName();
                        ScattersIntervalSet resolved = req.contactsIntervalSets().stream()
                                .filter(s -> setName == null ? true : setName.equals(s.name()))
                                .findFirst()
                                .orElse(req.contactsIntervalSets().isEmpty() ? null : req.contactsIntervalSets().get(0));
                        required = (resolved != null && resolved.intervals() != null) ? resolved.intervals().size() : 0;
                        String usedSet = resolved != null ? resolved.name() : "?";
                        requiredDesc = required + " (one per interval in set '" + usedSet + "')";
                    } else {
                        required = sw - req.minMatch() + 1;
                        requiredDesc = required + " (screenWidth − minMatch + 1 = " + sw + " − " + req.minMatch() + " + 1)";
                    }
                    if (sym.paytable().size() != required)
                        throw new IllegalArgumentException("Symbol " + sym.symbolId() + " paytable must have exactly "
                                + requiredDesc + " value(s)");
                    List<Double> pt = sym.paytable();
                    for (int i = 1; i < pt.size(); i++) {
                        if (pt.get(i) < pt.get(i - 1))
                            throw new IllegalArgumentException("Symbol " + sym.symbolId()
                                    + " paytable must be non-decreasing: entry[" + i + "]=" + pt.get(i)
                                    + " < entry[" + (i-1) + "]=" + pt.get(i-1));
                    }
                }
            }
            if (sym.type() == SymbolType.WILD) {
                if (sym.wildAggregation() == null)
                    throw new IllegalArgumentException("Symbol " + sym.symbolId() + " wildAggregation must be set");
                if (sym.wildAggregation() != WildMultiplierAggregation.SEQUENCE
                        && sym.wildAggregation() != WildMultiplierAggregation.NONE
                        && sym.wildMultiplier() <= 0)
                    throw new IllegalArgumentException("Symbol " + sym.symbolId() + " wildMultiplier must be > 0");
                if (sym.wildAggregation() == WildMultiplierAggregation.SEQUENCE) {
                    if (sym.wildSequence() == null || sym.wildSequence().isEmpty())
                        throw new IllegalArgumentException("Symbol " + sym.symbolId() + " wildSequence must be provided for SEQUENCE aggregation");
                    if (sym.wildSequence().size() > sw)
                        throw new IllegalArgumentException("Symbol " + sym.symbolId() + " wildSequence length (" + sym.wildSequence().size() + ") exceeds screenWidth (" + sw + ")");
                }
            }
        }
    }
}
