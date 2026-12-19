/*
 * BbrCongestionControl.java
 * Copyright (C) 2026 Chris Burdess
 *
 * This file is part of gumdrop, a multipurpose Java server.
 * For more information please visit https://www.nongnu.org/gumdrop/
 *
 * gumdrop is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * gumdrop is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with gumdrop.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.bluezoo.gumdrop.quic.recovery;

import java.util.Random;

/**
 * BBRv3, following draft-ietf-ccwg-bbr-07. It models the path by the
 * fastest rate data has been delivered at and the shortest round trip seen,
 * paces at the former and keeps in flight a small multiple of their
 * product. Loss does not by itself slow it: only loss above 2% of a flight
 * bounds the model.
 *
 * <p>A connection passes through Startup, Drain and then ProbeBW, which
 * cycles DOWN, CRUISE, REFILL and UP, with ProbeRTT whenever the minimum
 * round-trip time has not been seen for ten seconds. The draft's undoing of
 * a response to spurious loss is not implemented, as spurious loss is not
 * detected, nor its requests for a different acknowledgement rate.
 *
 * <p>Where the draft's pseudocode leaves out a gain its table gives, the
 * table is followed.
 *
 * <p>Not thread-safe: one instance per connection.
 *
 * @author <a href='mailto:dog@gnu.org'>Chris Burdess</a>
 */
final class BbrCongestionControl implements CongestionControl {

    static final int STARTUP = 0;
    static final int DRAIN = 1;
    static final int PROBE_BW_DOWN = 2;
    static final int PROBE_BW_CRUISE = 3;
    static final int PROBE_BW_REFILL = 4;
    static final int PROBE_BW_UP = 5;
    static final int PROBE_RTT = 6;

    private static final double STARTUP_PACING_GAIN = 2.77;
    private static final double DRAIN_PACING_GAIN = 0.5;
    private static final double DOWN_PACING_GAIN = 0.9;
    private static final double UP_PACING_GAIN = 1.25;
    private static final double DEFAULT_CWND_GAIN = 2.0;
    private static final double UP_CWND_GAIN = 2.25;
    private static final double PROBE_RTT_CWND_GAIN = 0.5;
    private static final long PROBE_RTT_DURATION_MICROS = 200_000;
    private static final long MIN_RTT_FILTER_MICROS = 10_000_000;
    private static final int EXTRA_ACKED_ROUNDS = 10;
    private static final double LOSS_THRESHOLD = 0.02;
    private static final double BETA = 0.7;
    private static final double HEADROOM = 0.15;
    private static final double PACING_MARGIN = 0.99;
    private static final int STARTUP_FULL_LOSS_COUNT = 6;
    private static final int FULL_BW_ROUNDS = 3;
    private static final double FULL_BW_GROWTH = 1.25;
    private static final int MAX_RENO_ROUNDS = 63;
    private static final int MAX_PROBE_UP_ROUNDS = 30;
    private static final long MAX_SEND_QUANTUM = 65536;
    private static final long UNBOUNDED = Long.MAX_VALUE;

    private final Random random;
    private int mds;
    private long initialCwnd;
    private long minPipeCwnd;

    private long bytesInFlight;
    private long cwnd;
    private double pacingRate;          // bytes per microsecond; 0 until there is an RTT
    private double pacingGain;
    private double cwndGain;
    private long sendQuantum;
    private int state;

    // round counting, in bytes delivered
    private long delivered;
    private long nextRoundDelivered;
    private long roundCount;
    private boolean roundStart;

    // the model
    private final double[] maxBwSlots = new double[2];
    private int cycleCount;
    private double bw;
    private double bwShortterm;
    private long inflightShortterm;
    private long inflightLongterm;
    private long minRtt;
    private long minRttStamp;
    private final long[] extraAcked = new long[EXTRA_ACKED_ROUNDS];
    private final long[] extraAckedRound = new long[EXTRA_ACKED_ROUNDS];
    private long extraAckedStart;
    private boolean extraAckedStarted;
    private long extraAckedDelivered;

    // loss, round by round
    private double bwLatest;
    private long inflightLatest;
    private long lossRoundDelivered;
    private boolean lossRoundStart;
    private boolean lossInRound;
    private int lossEventsInRound;
    private long recoveryStartMicros;
    private boolean inRecovery;
    private long priorCwnd;

    // full pipe
    private double fullBw;
    private int fullBwCount;
    private boolean fullBwNow;
    private boolean fullBwReached;
    private long drainStartRound;

    // probing
    private long cycleStampMicros;
    private long probeWaitMicros;
    private int roundsSinceProbeUp;
    private int probeUpRounds;
    private long probeUpAcked;
    private long probeUpAckedPerIncrement;
    private boolean checkProbeLoss;
    private boolean previousProbeTooHigh;
    private boolean previousProbePrecautionary;
    private boolean probeStopping;
    private boolean cwndLimited;

    private long probeRttDoneMicros;
    private boolean probeRttDoneSet;
    private boolean probeRttRoundDone;
    private boolean idleRestart;

    BbrCongestionControl(int maxDatagramSize, long seed) {
        this.random = new Random(seed);
        setSizes(maxDatagramSize);
        reset();
    }

    private void setSizes(int maxDatagramSize) {
        mds = maxDatagramSize;
        initialCwnd = Math.min(10L * mds, Math.max(2L * mds, 14720));
        minPipeCwnd = 4L * mds;
    }

    @Override
    public void reset() {
        cwnd = initialCwnd;
        pacingRate = 0;
        sendQuantum = 2L * mds;
        delivered = 0;
        nextRoundDelivered = 0;
        roundCount = 0;
        maxBwSlots[0] = 0;
        maxBwSlots[1] = 0;
        cycleCount = 0;
        bw = 0;
        bwShortterm = Double.POSITIVE_INFINITY;
        inflightShortterm = UNBOUNDED;
        inflightLongterm = UNBOUNDED;
        minRtt = UNBOUNDED;
        for (int i = 0; i < EXTRA_ACKED_ROUNDS; i++) {
            extraAcked[i] = 0;
            extraAckedRound[i] = 0;
        }
        extraAckedStarted = false;
        extraAckedDelivered = 0;
        bwLatest = 0;
        inflightLatest = 0;
        lossRoundDelivered = 0;
        lossInRound = false;
        lossEventsInRound = 0;
        inRecovery = false;
        priorCwnd = 0;
        resetFullBw();
        fullBwReached = false;
        probeUpRounds = 0;
        probeUpAcked = 0;
        probeUpAckedPerIncrement = UNBOUNDED;
        checkProbeLoss = false;
        previousProbeTooHigh = false;
        previousProbePrecautionary = false;
        probeStopping = false;
        cwndLimited = false;
        probeRttDoneSet = false;
        idleRestart = false;
        enterStartup();
    }

    int getState() {
        return state;
    }

    @Override
    public CongestionAlgorithm getAlgorithm() {
        return CongestionAlgorithm.BBR;
    }

    @Override
    public long getCongestionWindow() {
        return cwnd;
    }

    @Override
    public long getBytesInFlight() {
        return bytesInFlight;
    }

    @Override
    public long getSsthresh() {
        return Long.MAX_VALUE;
    }

    @Override
    public double getLossReductionFactor() {
        return BETA;
    }

    @Override
    public boolean canSend(int bytes) {
        return bytesInFlight + bytes <= cwnd;
    }

    @Override
    public double getPacingRate(long smoothedRttMicros) {
        if (pacingRate == 0 && smoothedRttMicros > 0) {
            pacingRate = STARTUP_PACING_GAIN * initialCwnd / smoothedRttMicros;
        }
        return pacingRate == 0 ? Double.POSITIVE_INFINITY : pacingRate;
    }

    @Override
    public long getSendQuantum() {
        return sendQuantum;
    }

    @Override
    public boolean marksSamplesApplicationLimited() {
        // what goes while probing the round trip says nothing of the rate
        return state == PROBE_RTT;
    }

    @Override
    public void onPacketSent(int sentBytes) {
        bytesInFlight += sentBytes;
        if (bytesInFlight + mds > cwnd) {
            cwndLimited = true;
        }
    }

    @Override
    public void onRestartFromIdle(long nowMicros) {
        idleRestart = true;
        extraAckedStart = nowMicros;
        extraAckedStarted = true;
        extraAckedDelivered = 0;
        if (isProbeBw()) {
            setPacingRateWithGain(1.0);
        } else if (state == PROBE_RTT) {
            checkProbeRttDone(nowMicros);
        }
    }

    @Override
    public void onPacketAcked(long sentTimeMicros, int sentBytes, boolean appOrFlowControlLimited, long nowMicros,
            long smoothedRttMicros) {
        bytesInFlight -= sentBytes;
        if (inRecovery && sentTimeMicros > recoveryStartMicros) {
            inRecovery = false;
            restoreCwnd();
        }
    }

    @Override
    public void onRttSample(long latestRttMicros) {
        // the minimum is taken from the rate samples
    }

    @Override
    public void removeFromBytesInFlight(int sentBytes) {
        bytesInFlight -= sentBytes;
    }

    @Override
    public void onCongestionEvent(long sentTimeMicros, long nowMicros) {
        if (!inRecovery) {
            saveCwnd();
            inRecovery = true;
            recoveryStartMicros = nowMicros;
        }
    }

    @Override
    public void onEcnCongestion(long sentTimeMicros, long nowMicros) {
        noteLoss();
        onCongestionEvent(sentTimeMicros, nowMicros);
    }

    @Override
    public void onPersistentCongestion() {
        saveCwnd();
        cwnd = Math.max(bytesInFlight + mds, minPipeCwnd);
    }

    @Override
    public void setMaxDatagramSize(int maxDatagramSize) {
        setSizes(maxDatagramSize);
        cwnd = Math.max(cwnd, minPipeCwnd);
    }

    @Override
    public void onPacketLost(int sentBytes, long txInFlight, long lostSinceSent, boolean appLimited,
            long nowMicros) {
        noteLoss();
        lossEventsInRound++;
        if (!checkProbeLoss || lostSinceSent <= txInFlight * LOSS_THRESHOLD) {
            return;
        }
        // where in the flight the loss rate crossed the threshold
        long inflightBefore = txInFlight - sentBytes;
        long lostBefore = lostSinceSent - sentBytes;
        long prefix = (long) ((LOSS_THRESHOLD * inflightBefore - lostBefore) / (1 - LOSS_THRESHOLD));
        inflightTooHigh(inflightBefore + prefix, appLimited, nowMicros);
    }

    private void noteLoss() {
        if (!lossInRound) {
            lossRoundDelivered = delivered;
        }
        lossInRound = true;
    }

    private void inflightTooHigh(long txInFlight, boolean appLimited, long nowMicros) {
        previousProbeTooHigh = true;
        checkProbeLoss = false;
        if (!appLimited) {
            inflightLongterm = Math.max(txInFlight, (long) (targetInflight() * BETA));
        }
        if (state == PROBE_BW_UP) {
            startProbeBwDown(nowMicros);
        }
    }

    @Override
    public void onRateSample(RateSample sample) {
        long now = sample.nowMicros;
        // the model
        lossRoundStart = false;
        bwLatest = Math.max(bwLatest, sample.getDeliveryRate());
        inflightLatest = Math.max(inflightLatest, sample.getDelivered());
        delivered = sample.getTotalDelivered();
        if (sample.getPriorDelivered() >= lossRoundDelivered) {
            lossRoundDelivered = delivered;
            lossRoundStart = true;
        }
        updateMaxBw(sample);
        if (lossRoundStart) {
            adaptLowerBounds();
            lossInRound = false;
        }
        updateExtraAcked(sample, now);
        checkFullBwReached(sample);
        checkStartupHighLoss(sample);
        if (state == STARTUP && fullBwReached) {
            enterDrain();
        }
        checkDrainDone(now);
        updateProbeBwPhase(sample, now);
        boolean minRttExpired = updateMinRtt(sample, now);
        checkProbeRtt(minRttExpired, sample, now);
        if (lossRoundStart) {
            bwLatest = sample.getDeliveryRate();
            inflightLatest = sample.getDelivered();
            lossEventsInRound = 0;
        }
        bw = Math.min(maxBw(), bwShortterm);
        // the controls
        setPacingRateWithGain(pacingGain);
        updateSendQuantum();
        setCwnd(sample);
    }

    private double maxBw() {
        return Math.max(maxBwSlots[0], maxBwSlots[1]);
    }

    private void startRound() {
        nextRoundDelivered = delivered;
    }

    private void updateMaxBw(RateSample sample) {
        roundStart = sample.getPriorDelivered() >= nextRoundDelivered;
        if (roundStart) {
            startRound();
            roundCount++;
            roundsSinceProbeUp++;
        }
        double rate = sample.getDeliveryRate();
        if (rate > 0 && (rate >= maxBw() || !sample.isAppLimited())) {
            maxBwSlots[cycleCount & 1] = Math.max(maxBwSlots[cycleCount & 1], rate);
        }
    }

    private void adaptLowerBounds() {
        if (state == STARTUP || state == PROBE_BW_REFILL || state == PROBE_BW_UP || !lossInRound) {
            return;
        }
        if (bwShortterm == Double.POSITIVE_INFINITY) {
            bwShortterm = maxBw();
        }
        if (inflightShortterm == UNBOUNDED) {
            inflightShortterm = cwnd;
        }
        bwShortterm = Math.max(bwLatest, BETA * bwShortterm);
        inflightShortterm = Math.max(inflightLatest, (long) (BETA * inflightShortterm));
    }

    private void resetShortTermModel() {
        bwShortterm = Double.POSITIVE_INFINITY;
        inflightShortterm = UNBOUNDED;
    }

    // How far acknowledgements run ahead of the rate, when they come in bunches.
    private void updateExtraAcked(RateSample sample, long now) {
        if (!extraAckedStarted) {
            extraAckedStarted = true;
            extraAckedStart = now;
        }
        long expected = (long) (bw * (now - extraAckedStart));
        if (extraAckedDelivered <= expected) {
            extraAckedDelivered = 0;
            extraAckedStart = now;
            expected = 0;
        }
        extraAckedDelivered += sample.getNewlyAckedBytes();
        long extra = Math.min(extraAckedDelivered - expected, cwnd);
        int slot = (int) (roundCount % EXTRA_ACKED_ROUNDS);
        if (extraAckedRound[slot] != roundCount) {
            extraAckedRound[slot] = roundCount;
            extraAcked[slot] = 0;
        }
        extraAcked[slot] = Math.max(extraAcked[slot], extra);
    }

    private long maxExtraAcked() {
        int window = fullBwReached ? EXTRA_ACKED_ROUNDS : 1;
        long max = 0;
        for (int i = 0; i < EXTRA_ACKED_ROUNDS; i++) {
            if (roundCount - extraAckedRound[i] < window) {
                max = Math.max(max, extraAcked[i]);
            }
        }
        return max;
    }

    private void resetFullBw() {
        fullBw = 0;
        fullBwCount = 0;
        fullBwNow = false;
    }

    private void checkFullBwReached(RateSample sample) {
        if (fullBwNow || !roundStart || sample.isAppLimited()) {
            return;
        }
        if (sample.getDeliveryRate() >= fullBw * FULL_BW_GROWTH) {
            resetFullBw();
            fullBw = sample.getDeliveryRate();
            return;
        }
        fullBwCount++;
        fullBwNow = fullBwCount >= FULL_BW_ROUNDS;
        if (fullBwNow) {
            fullBwReached = true;
        }
    }

    private void checkStartupHighLoss(RateSample sample) {
        if (fullBwReached || !lossRoundStart || !inRecovery || lossEventsInRound < STARTUP_FULL_LOSS_COUNT
                || sample.getLost() <= sample.getTxInFlight() * LOSS_THRESHOLD) {
            return;
        }
        fullBwReached = true;
        inflightLongterm = Math.max(bdp(maxBw(), 1.0), inflightLatest);
    }

    private void enterStartup() {
        state = STARTUP;
        pacingGain = STARTUP_PACING_GAIN;
        cwndGain = DEFAULT_CWND_GAIN;
    }

    private void enterDrain() {
        state = DRAIN;
        pacingGain = DRAIN_PACING_GAIN;
        cwndGain = DEFAULT_CWND_GAIN;
        drainStartRound = roundCount;
    }

    private void checkDrainDone(long now) {
        if (state == DRAIN && (bytesInFlight <= inflight(1.0) || roundCount > drainStartRound + 3)) {
            startProbeBwDown(now);
        }
    }

    private boolean isProbeBw() {
        return state >= PROBE_BW_DOWN && state <= PROBE_BW_UP;
    }

    private void startProbeBwDown(long now) {
        lossInRound = false;
        lossEventsInRound = 0;
        bwLatest = 0;
        inflightLatest = 0;
        probeUpAckedPerIncrement = UNBOUNDED;
        roundsSinceProbeUp = random.nextInt(2);
        probeWaitMicros = 2_000_000 + random.nextInt(1_000_000);
        cycleStampMicros = now;
        probeStopping = true;
        startRound();
        state = PROBE_BW_DOWN;
        pacingGain = DOWN_PACING_GAIN;
        cwndGain = DEFAULT_CWND_GAIN;
    }

    private void startProbeBwCruise() {
        state = PROBE_BW_CRUISE;
        pacingGain = 1.0;
        cwndGain = DEFAULT_CWND_GAIN;
    }

    private void startProbeBwRefill() {
        resetShortTermModel();
        probeUpRounds = 0;
        probeUpAcked = 0;
        previousProbePrecautionary = false;
        probeStopping = false;
        startRound();
        state = PROBE_BW_REFILL;
        pacingGain = 1.0;
        cwndGain = DEFAULT_CWND_GAIN;
    }

    private void startProbeBwUp(RateSample sample) {
        startRound();
        resetFullBw();
        fullBw = sample.getDeliveryRate();
        state = PROBE_BW_UP;
        pacingGain = UP_PACING_GAIN;
        cwndGain = UP_CWND_GAIN;
        raiseInflightLongtermSlope();
    }

    private void raiseInflightLongtermSlope() {
        long growth = 1L << probeUpRounds;
        probeUpRounds = Math.min(probeUpRounds + 1, MAX_PROBE_UP_ROUNDS);
        probeUpAckedPerIncrement = Math.max(cwnd / growth, mds);
    }

    private void probeInflightLongtermUpward(RateSample sample) {
        if (!cwndLimited || cwnd < inflightLongterm) {
            return;
        }
        probeUpAcked += sample.getNewlyAckedBytes();
        if (probeUpAcked >= probeUpAckedPerIncrement) {
            long increments = probeUpAcked / probeUpAckedPerIncrement;
            probeUpAcked -= increments * probeUpAckedPerIncrement;
            inflightLongterm += increments * mds;
        }
        if (roundStart) {
            raiseInflightLongtermSlope();
        }
    }

    // Returns true if the phase changed.
    private boolean adaptLongTermModel(RateSample sample, long now) {
        if (probeStopping && roundStart) {
            checkProbeLoss = false;
            probeStopping = false;
            if (isProbeBw() && !sample.isAppLimited()) {
                // the samples of the last probe are in: age the filter
                cycleCount++;
                maxBwSlots[cycleCount & 1] = 0;
            }
        }
        if (isProbeBw() && previousProbePrecautionary && !previousProbeTooHigh) {
            startProbeBwRefill();
            return true;
        }
        if (sample.getLost() <= sample.getTxInFlight() * LOSS_THRESHOLD) {
            if (inflightLongterm != UNBOUNDED) {
                inflightLongterm = Math.max(inflightLongterm, sample.getTxInFlight());
                if (state == PROBE_BW_UP) {
                    probeInflightLongtermUpward(sample);
                }
            }
        }
        return false;
    }

    private void updateProbeBwPhase(RateSample sample, long now) {
        if (!fullBwReached || adaptLongTermModel(sample, now)) {
            return;
        }
        if (state == PROBE_BW_DOWN) {
            if (!timeToProbe(now) && timeToCruise()) {
                startProbeBwCruise();
            }
        } else if (state == PROBE_BW_CRUISE) {
            timeToProbe(now);
        } else if (state == PROBE_BW_REFILL) {
            if (roundStart) {
                checkProbeLoss = true;
                startProbeBwUp(sample);
            }
        } else if (state == PROBE_BW_UP && timeToGoDown(sample)) {
            previousProbeTooHigh = false;
            startProbeBwDown(now);
        }
    }

    // Probes again after two to three seconds, or as many rounds as Reno
    // would take to use the same window.
    private boolean timeToProbe(long now) {
        long renoRounds = Math.min(targetInflight() / mds, MAX_RENO_ROUNDS);
        if (now > cycleStampMicros + probeWaitMicros || roundsSinceProbeUp >= renoRounds) {
            startProbeBwRefill();
            return true;
        }
        return false;
    }

    private boolean timeToCruise() {
        return bytesInFlight <= inflightWithHeadroom() && bytesInFlight <= inflight(1.0);
    }

    private boolean timeToGoDown(RateSample sample) {
        if (previousProbeTooHigh && bytesInFlight >= inflightLongterm) {
            previousProbePrecautionary = true;
            return true;
        }
        if (cwndLimited && cwnd >= inflightLongterm) {
            // held back by the bound, not by the path: keep looking
            resetFullBw();
            fullBw = sample.getDeliveryRate();
            return false;
        }
        return fullBwNow;
    }

    private long inflightWithHeadroom() {
        if (inflightLongterm == UNBOUNDED) {
            return UNBOUNDED;
        }
        long headroom = Math.max(mds, (long) (HEADROOM * inflightLongterm));
        return Math.max(inflightLongterm - headroom, minPipeCwnd);
    }

    // Returns whether the minimum had not been seen again within its window.
    private boolean updateMinRtt(RateSample sample, long now) {
        boolean expired = minRtt != UNBOUNDED && now > minRttStamp + MIN_RTT_FILTER_MICROS;
        long rtt = sample.getRttMicros();
        if (rtt >= 0 && (rtt < minRtt || expired)) {
            minRtt = rtt;
            minRttStamp = now;
        }
        return expired;
    }

    private void checkProbeRtt(boolean minRttExpired, RateSample sample, long now) {
        if (state != PROBE_RTT && minRttExpired && !idleRestart) {
            saveCwnd();
            state = PROBE_RTT;
            pacingGain = 1.0;
            cwndGain = PROBE_RTT_CWND_GAIN;
            probeRttDoneSet = false;
            probeStopping = true;
            startRound();
        }
        if (state == PROBE_RTT) {
            if (!probeRttDoneSet && bytesInFlight <= probeRttCwnd()) {
                probeRttDoneSet = true;
                probeRttDoneMicros = now + PROBE_RTT_DURATION_MICROS;
                probeRttRoundDone = false;
                startRound();
            } else if (probeRttDoneSet) {
                probeRttRoundDone |= roundStart;
                if (probeRttRoundDone) {
                    checkProbeRttDone(now);
                }
            }
        }
        if (sample.getDelivered() > 0) {
            idleRestart = false;
        }
    }

    private void checkProbeRttDone(long now) {
        if (!probeRttDoneSet || now <= probeRttDoneMicros) {
            return;
        }
        minRttStamp = now;
        restoreCwnd();
        resetShortTermModel();
        if (fullBwReached) {
            startProbeBwDown(now);
            startProbeBwCruise();
        } else {
            enterStartup();
        }
    }

    private void setPacingRateWithGain(double gain) {
        if (bw <= 0) {
            return;
        }
        double rate = gain * bw * PACING_MARGIN;
        if (fullBwReached || rate > pacingRate) {
            pacingRate = rate;
        }
    }

    private void updateSendQuantum() {
        long quantum = (long) (pacingRate * 1000);
        sendQuantum = Math.max(Math.min(quantum, MAX_SEND_QUANTUM), 2L * mds);
    }

    private long bdp(double rate, double gain) {
        if (minRtt == UNBOUNDED) {
            return initialCwnd;
        }
        return (long) (gain * rate * minRtt);
    }

    private long quantized(long inflight) {
        long budget = Math.max(Math.max(inflight, sendQuantum), minPipeCwnd);
        return state == PROBE_BW_UP ? budget + 2L * mds : budget;
    }

    private long inflight(double gain) {
        return quantized(bdp(bw, gain));
    }

    private long targetInflight() {
        return Math.min(bdp(bw, 1.0), cwnd);
    }

    private long probeRttCwnd() {
        return Math.max(bdp(bw, PROBE_RTT_CWND_GAIN), minPipeCwnd);
    }

    private void saveCwnd() {
        priorCwnd = !inRecovery && state != PROBE_RTT ? cwnd : Math.max(priorCwnd, cwnd);
    }

    private void restoreCwnd() {
        cwnd = Math.max(cwnd, priorCwnd);
    }

    private void setCwnd(RateSample sample) {
        long maxInflight = quantized(bdp(bw, cwndGain) + maxExtraAcked());
        long acked = sample.getNewlyAckedBytes();
        if (fullBwReached) {
            cwnd = Math.min(cwnd + acked, maxInflight);
        } else if (cwnd < maxInflight || delivered < initialCwnd) {
            cwnd += acked;
        }
        cwnd = Math.max(cwnd, minPipeCwnd);
        if (state == PROBE_RTT) {
            cwnd = Math.min(cwnd, probeRttCwnd());
        }
        long bound = UNBOUNDED;
        if (isProbeBw() && state != PROBE_BW_CRUISE) {
            bound = inflightLongterm;
        } else if (state == PROBE_RTT || state == PROBE_BW_CRUISE) {
            bound = inflightWithHeadroom();
        }
        bound = Math.max(Math.min(bound, inflightShortterm), minPipeCwnd);
        cwnd = Math.min(cwnd, bound);
        if (roundStart) {
            cwndLimited = bytesInFlight + mds > cwnd;
        }
    }
}
