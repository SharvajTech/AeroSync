package com.aerosync.propagation;

import com.aerosync.model.Disruption;
import com.aerosync.model.ResolutionProposal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Identifies the assumptions an airport's proposals are generated from: the
 * disruption itself and every accepted or executed decision at an airport
 * with a smaller hop (upstream). When it changes, the airport's pending and
 * not-yet-executed accepted proposals are re-evaluated.
 */
public final class BasisFingerprint {

    private BasisFingerprint() {
    }

    public static String of(Disruption disruption, int airportHop, Collection<ResolutionProposal> proposals) {
        StringBuilder basis = new StringBuilder()
                .append("type=").append(disruption.getType())
                .append(";delay=").append(disruption.getDelayMinutes())
                .append(";depth=").append(disruption.getPropagationMaxDepth())
                .append(";status=").append(disruption.getStatus() == Disruption.DisruptionStatus.RESOLVED ? "RESOLVED" : "OPEN");
        List<ResolutionProposal> upstream = upstreamInEffect(airportHop, proposals);
        for (ResolutionProposal proposal : upstream) {
            basis.append(";p").append(proposal.getId()).append('=').append(proposal.getActionKey());
        }
        return sha256(basis.toString()).substring(0, 32);
    }

    /** Accepted or executed proposals at airports upstream of the given hop, oldest id first. */
    public static List<ResolutionProposal> upstreamInEffect(int airportHop, Collection<ResolutionProposal> proposals) {
        return proposals.stream()
                .filter(p -> p.isInEffect() && p.getHop() < airportHop)
                .sorted(Comparator.comparing(ResolutionProposal::getId))
                .toList();
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
