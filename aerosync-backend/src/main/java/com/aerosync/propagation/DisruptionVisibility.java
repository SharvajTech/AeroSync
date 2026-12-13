package com.aerosync.propagation;

import com.aerosync.model.Disruption;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.security.AirportScope;

import java.util.Collection;

/**
 * Who may see what of a shared disruption (enforced in the services, never
 * only in the dashboard).
 *
 * <ul>
 *   <li>The disruption, its propagation tree and the affected flights in it:
 *       users of any involved airport (origin, or reached by propagation), or
 *       of the flight's own airports.</li>
 *   <li>Proposals of an airport: users of that airport, in full.</li>
 *   <li>Decisions of an upstream airport (smaller hop than one of the user's
 *       airports): accepted, rejected, executed, or superseded after a
 *       decision; never its pending proposals.</li>
 *   <li>Downstream airports' proposals and decisions: only with access to
 *       those airports.</li>
 * </ul>
 * <p>Seeing a propagated disruption gives no access to the other airport's
 * flight lists, operations or graph endpoints; those keep their own checks.</p>
 */
public final class DisruptionVisibility {

    private DisruptionVisibility() {
    }

    public static boolean canView(AirportScope scope, Disruption disruption, Collection<DisruptionAirport> involved) {
        if (scope.isUnrestricted()) {
            return true;
        }
        if (disruption.getOriginAirport() != null
                && scope.canView(disruption.getOriginAirport(), disruption.getDestinationAirport())) {
            return true;
        }
        for (DisruptionAirport airport : involved) {
            if (scope.includes(airport.getAirportCode())) {
                return true;
            }
        }
        return false;
    }

    /** Largest hop among the user's airports in this disruption, -1 when none. */
    public static int userMaxHop(AirportScope scope, Collection<DisruptionAirport> involved) {
        int max = -1;
        for (DisruptionAirport airport : involved) {
            if (scope.isUnrestricted() || scope.includes(airport.getAirportCode())) {
                max = Math.max(max, airport.getHop());
            }
        }
        return max;
    }

    public static boolean canSeeProposal(AirportScope scope, ResolutionProposal proposal,
                                         Collection<DisruptionAirport> involved) {
        if (scope.isUnrestricted() || scope.includes(proposal.getAirportCode())) {
            return true;
        }
        return isDecision(proposal) && proposal.getHop() < userMaxHop(scope, involved);
    }

    /** Accepted, rejected, executed, or superseded after it had been decided. */
    public static boolean isDecision(ResolutionProposal proposal) {
        ProposalStatus status = proposal.getStatus();
        return status == ProposalStatus.ACCEPTED || status == ProposalStatus.REJECTED
                || status == ProposalStatus.EXECUTED
                || (status == ProposalStatus.SUPERSEDED && proposal.getDecidedBy() != null);
    }

    public static boolean canOperate(AirportScope scope, String airportCode) {
        return scope.canOperate(airportCode);
    }
}
