package com.aerosync.propagation;

import com.aerosync.dto.propagation.DecisionDto;
import com.aerosync.dto.propagation.DisruptionSummaryDto;
import com.aerosync.dto.propagation.InvolvedAirportDto;
import com.aerosync.dto.propagation.PageDto;
import com.aerosync.dto.propagation.PropagatedFlightDto;
import com.aerosync.dto.propagation.PropagationTreeDto;
import com.aerosync.dto.propagation.ProposalDto;
import com.aerosync.events.OperationalEventDto;
import com.aerosync.exception.InvalidRequestParameterException;
import com.aerosync.exception.ResourceNotFoundException;
import com.aerosync.model.Airport;
import com.aerosync.model.Disruption;
import com.aerosync.model.DisruptionAirport;
import com.aerosync.model.DisruptionPropagation;
import com.aerosync.model.OperationalEvent;
import com.aerosync.model.ProposalDecision;
import com.aerosync.model.ProposalStatus;
import com.aerosync.model.ResolutionProposal;
import com.aerosync.repository.AirportRepository;
import com.aerosync.repository.DisruptionAirportRepository;
import com.aerosync.repository.DisruptionPropagationRepository;
import com.aerosync.repository.DisruptionRepository;
import com.aerosync.repository.FlightDependencyRepository;
import com.aerosync.repository.OperationalEventRepository;
import com.aerosync.repository.ProposalDecisionRepository;
import com.aerosync.repository.ResolutionProposalRepository;
import com.aerosync.security.AirportScope;
import com.aerosync.security.AuthenticatedUser;
import com.aerosync.service.DisruptionService;
import com.aerosync.service.OperationalRecordMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Read side of the shared-disruption workflow. Every method checks that the
 * user may see the disruption (404 otherwise, so other airports' disruptions
 * are not revealed) and returns only the proposals and decisions
 * {@link DisruptionVisibility} allows.
 */
@Service
public class DisruptionQueryService {

    public static final int MAX_PAGE_SIZE = 100;

    private final DisruptionRepository disruptions;
    private final DisruptionAirportRepository airports;
    private final DisruptionPropagationRepository propagations;
    private final ResolutionProposalRepository proposals;
    private final ProposalDecisionRepository decisions;
    private final OperationalEventRepository events;
    private final FlightDependencyRepository dependencies;
    private final AirportRepository airportRepository;
    private final DisruptionService disruptionService;
    private final NetworkData network;

    public DisruptionQueryService(DisruptionRepository disruptions, DisruptionAirportRepository airports,
                                  DisruptionPropagationRepository propagations, ResolutionProposalRepository proposals,
                                  ProposalDecisionRepository decisions, OperationalEventRepository events,
                                  FlightDependencyRepository dependencies, AirportRepository airportRepository,
                                  DisruptionService disruptionService, NetworkData network) {
        this.disruptions = disruptions;
        this.airports = airports;
        this.propagations = propagations;
        this.proposals = proposals;
        this.decisions = decisions;
        this.events = events;
        this.dependencies = dependencies;
        this.airportRepository = airportRepository;
        this.disruptionService = disruptionService;
        this.network = network;
    }

    /** Summaries of the disruptions the user may see, newest first. */
    @Transactional(readOnly = true)
    public List<DisruptionSummaryDto> summaries(AuthenticatedUser user, AirportScope scope) {
        List<Disruption> visible = new ArrayList<>(disruptionService.getDisruptions(scope));
        visible.sort(Comparator.comparing(Disruption::getId).reversed());
        List<Long> networkIds = visible.stream().filter(Disruption::isNetwork).map(Disruption::getId).toList();
        Map<Long, List<DisruptionAirport>> involved = new HashMap<>();
        Map<Long, List<ResolutionProposal>> byDisruption = new HashMap<>();
        if (!networkIds.isEmpty()) {
            for (DisruptionAirport airport : airports.findByDisruptionIdIn(networkIds)) {
                involved.computeIfAbsent(airport.getDisruptionId(), k -> new ArrayList<>()).add(airport);
            }
            for (ResolutionProposal proposal : proposals.findByDisruptionIdInAndStatusIn(networkIds,
                    List.of(ProposalStatus.values()))) {
                byDisruption.computeIfAbsent(proposal.getDisruptionId(), k -> new ArrayList<>()).add(proposal);
            }
        }
        List<DisruptionSummaryDto> result = new ArrayList<>();
        for (Disruption disruption : visible) {
            result.add(summary(disruption, user, involved.getOrDefault(disruption.getId(), List.of()),
                    byDisruption.getOrDefault(disruption.getId(), List.of()), null));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public DisruptionSummaryDto detail(long disruptionId, AuthenticatedUser user) {
        Disruption disruption = visibleDisruption(disruptionId, user);
        List<DisruptionAirport> involved = airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId);
        List<ResolutionProposal> all = proposals.findByDisruptionIdOrderByIdAsc(disruptionId);
        Integer affected = disruption.isNetwork()
                ? propagations.findByDisruptionIdOrderByHopAscIdAsc(disruptionId).size() : null;
        return summary(disruption, user, involved, all, affected);
    }

    @Transactional(readOnly = true)
    public PropagationTreeDto propagation(long disruptionId, AuthenticatedUser user) {
        Disruption disruption = visibleDisruption(disruptionId, user);
        List<DisruptionAirport> involved = airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId);
        List<DisruptionPropagation> records = propagations.findByDisruptionIdOrderByHopAscIdAsc(disruptionId);
        List<ResolutionProposal> visibleProposals = proposals.findByDisruptionIdOrderByIdAsc(disruptionId).stream()
                .filter(p -> DisruptionVisibility.canSeeProposal(user.scope(), p, involved)).toList();
        Set<UUID> ids = new HashSet<>();
        records.forEach(r -> ids.add(r.getFlightId()));
        Map<UUID, NetworkFlight> current = ids.isEmpty() ? Map.of() : network.flights(ids);

        List<PropagatedFlightDto> flights = new ArrayList<>();
        for (DisruptionPropagation record : records) {
            NetworkFlight flight = current.get(record.getFlightId());
            List<PropagatedFlightDto.FlightDecisionDto> flightDecisions = visibleProposals.stream()
                    .filter(p -> p.getAffectedFlightIds().contains(record.getFlightId().toString())
                            && p.getStatus() != ProposalStatus.SUPERSEDED)
                    .map(p -> new PropagatedFlightDto.FlightDecisionDto(p.getId(), p.getAirportCode(), p.getHop(),
                            p.getActionType().name(), p.getTitle(), p.getStatus().name()))
                    .toList();
            flights.add(new PropagatedFlightDto(record.getFlightId(), record.getFlightNumber(), record.getAirportCode(),
                    record.getArrivalAirportCode(),
                    flight == null ? null : flight.scheduledDeparture(),
                    flight == null ? null : flight.scheduledArrival(),
                    flight == null ? record.getFlightStatus() : flight.status().name(),
                    flight == null ? null : flight.delayMinutes(),
                    record.getExpectedDelayMinutes(), record.getHop(), record.getParentFlightId(),
                    record.getDependencyType() == null ? null : record.getDependencyType().name(), record.getPath(),
                    record.getSlackMinutes(), record.getPathImpactWeight(), record.getImpactNote(),
                    flight == null ? null : flight.aircraftRegistration(),
                    flight == null ? null : flight.aircraftType(), flightDecisions));
        }
        List<PropagationTreeDto.EdgeDto> edges = ids.isEmpty() ? List.of() : dependencies.findActiveTouching(ids).stream()
                .map(OperationalRecordMapper::toRecord)
                .filter(d -> ids.contains(d.sourceFlightId()) && ids.contains(d.targetFlightId()))
                .map(d -> new PropagationTreeDto.EdgeDto(d.dependencyId(), d.sourceFlightId(), d.targetFlightId(),
                        d.type().name(), d.impactWeight(), d.minimumConnectionMinutes()))
                .toList();
        return new PropagationTreeDto(disruptionId, disruption.getFlightInstanceId(),
                disruption.getPropagationMaxDepth() == null ? 0 : disruption.getPropagationMaxDepth(),
                disruption.getPropagationStatus() == null ? null : disruption.getPropagationStatus().name(),
                disruption.getPropagationNote(), flights, edges,
                involvedAirports(user, involved, proposals.findByDisruptionIdOrderByIdAsc(disruptionId)));
    }

    /** Proposals of the disruption the user may see, optionally of one airport; newest revision first. */
    @Transactional(readOnly = true)
    public List<ProposalDto> proposals(long disruptionId, AuthenticatedUser user, String airport) {
        visibleDisruption(disruptionId, user);
        List<DisruptionAirport> involved = airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId);
        String filter = airport == null || airport.isBlank() ? null : airport.trim().toUpperCase(java.util.Locale.ROOT);
        return proposals.findByDisruptionIdOrderByIdAsc(disruptionId).stream()
                .filter(p -> filter == null || p.getAirportCode().equals(filter))
                .filter(p -> DisruptionVisibility.canSeeProposal(user.scope(), p, involved))
                .sorted(Comparator.comparing(ResolutionProposal::getHop)
                        .thenComparing(ResolutionProposal::getAirportCode)
                        .thenComparing(ResolutionProposal::getId, Comparator.reverseOrder()))
                .map(p -> ProposalDto.of(p, user.scope(), user.canOperate()))
                .toList();
    }

    /** Decision history of the disruption the user may see, newest first. */
    @Transactional(readOnly = true)
    public PageDto<DecisionDto> history(long disruptionId, AuthenticatedUser user, int page, int size) {
        checkPage(page, size);
        visibleDisruption(disruptionId, user);
        List<DisruptionAirport> involved = airports.findByDisruptionIdOrderByHopAscAirportCodeAsc(disruptionId);
        Map<Long, ResolutionProposal> byId = new HashMap<>();
        proposals.findByDisruptionIdOrderByIdAsc(disruptionId).forEach(p -> byId.put(p.getId(), p));
        List<DecisionDto> all = new ArrayList<>();
        List<ProposalDecision> records = new ArrayList<>(decisions.findByDisruptionIdOrderByIdAsc(disruptionId));
        records.sort(Comparator.comparing(ProposalDecision::getId).reversed());
        for (ProposalDecision decision : records) {
            ResolutionProposal proposal = byId.get(decision.getProposalId());
            if (proposal == null || !(user.scope().isUnrestricted() || user.scope().includes(proposal.getAirportCode())
                    || proposal.getHop() < DisruptionVisibility.userMaxHop(user.scope(), involved))) {
                continue;
            }
            all.add(new DecisionDto(decision.getId(), decision.getProposalId(), proposal.getTitle(),
                    proposal.getActionType().name(), decision.getAirportCode(), proposal.getHop(),
                    decision.getDecision().name(), decision.getActor(), decision.getReason(),
                    decision.getProposalVersion(), decision.getCreatedAt()));
        }
        int from = Math.min(all.size(), page * size);
        int to = Math.min(all.size(), from + size);
        return new PageDto<>(all.subList(from, to), page, size, all.size());
    }

    /** Operational activity visible to the user (optionally of one disruption or airport), newest first. */
    @Transactional(readOnly = true)
    public PageDto<OperationalEventDto> activity(AuthenticatedUser user, AirportScope scope, Long disruptionId,
                                                 int page, int size) {
        checkPage(page, size);
        Collection<String> codes = scope.isUnrestricted()
                ? airportRepository.findAll().stream().map(Airport::getIataCode).toList()
                : scope.airports();
        if (codes.isEmpty()) {
            return new PageDto<>(List.of(), page, size, 0);
        }
        Page<OperationalEvent> result;
        if (disruptionId != null) {
            visibleDisruption(disruptionId, user);
            result = events.findVisibleForDisruption(disruptionId, codes, PageRequest.of(page, size));
        } else {
            result = events.findVisible(codes, PageRequest.of(page, size));
        }
        return new PageDto<>(result.getContent().stream().map(OperationalEventDto::of).toList(), page, size,
                result.getTotalElements());
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private Disruption visibleDisruption(long disruptionId, AuthenticatedUser user) {
        Disruption disruption = disruptions.findById(disruptionId)
                .orElseThrow(() -> new ResourceNotFoundException("Disruption not found: " + disruptionId));
        if (!disruptionService.isVisible(disruption, user.scope())) {
            // Same answer as for an unknown id: other airports' disruptions are not revealed.
            throw new ResourceNotFoundException("Disruption not found: " + disruptionId);
        }
        return disruption;
    }

    private DisruptionSummaryDto summary(Disruption d, AuthenticatedUser user, List<DisruptionAirport> involved,
                                         List<ResolutionProposal> all, Integer affected) {
        AirportScope scope = user.scope();
        List<InvolvedAirportDto> airportDtos = d.isNetwork() ? involvedAirports(user, involved, all) : null;
        Integer myHop = null;
        for (DisruptionAirport airport : involved) {
            if (scope.isUnrestricted() || scope.includes(airport.getAirportCode())) {
                myHop = myHop == null ? airport.getHop() : Math.min(myHop, airport.getHop());
            }
        }
        long pendingForMe = user.canOperate() ? all.stream()
                .filter(p -> p.getStatus() == ProposalStatus.PENDING && scope.canOperate(p.getAirportCode())).count() : 0;
        long decisionsVisible = all.stream()
                .filter(p -> DisruptionVisibility.isDecision(p) && DisruptionVisibility.canSeeProposal(scope, p, involved))
                .count();
        if (affected == null && d.isNetwork()) {
            affected = involved.stream().mapToInt(DisruptionAirport::getAffectedFlights).max().orElse(0);
        }
        return new DisruptionSummaryDto(d.getId(), d.getFlightId(), d.getFlightInstanceId(),
                d.getType() == null ? null : d.getType().name(), d.getStatus() == null ? null : d.getStatus().name(),
                d.getSeverity() == null ? null : d.getSeverity().name(), d.getConfidence(), d.getDescription(),
                d.getDelayMinutes(), d.getOriginAirport(), d.getDestinationAirport(), d.getDetectionSource(),
                d.getDetectionRule(), d.getReportedBy(), d.getDetectedAt(), d.getUpdatedAt(),
                d.isNetwork() ? "NETWORK" : "SINGLE_FLIGHT",
                d.getPropagationStatus() == null ? null : d.getPropagationStatus().name(), d.getPropagationMaxDepth(),
                d.getPropagationNote(), affected, airportDtos, myHop, pendingForMe, decisionsVisible, d.isActionable());
    }

    private static List<InvolvedAirportDto> involvedAirports(AuthenticatedUser user, List<DisruptionAirport> involved,
                                                             List<ResolutionProposal> all) {
        AirportScope scope = user.scope();
        List<InvolvedAirportDto> result = new ArrayList<>();
        for (DisruptionAirport airport : involved) {
            List<ResolutionProposal> local = all.stream()
                    .filter(p -> p.getAirportCode().equals(airport.getAirportCode())
                            && DisruptionVisibility.canSeeProposal(scope, p, involved))
                    .toList();
            boolean mine = scope.isUnrestricted() || scope.includes(airport.getAirportCode());
            result.add(new InvolvedAirportDto(airport.getAirportCode(), airport.getHop(),
                    airport.getInvolvement().name(), airport.getAffectedFlights(), airport.getMaxExpectedDelayMinutes(),
                    airport.getProposalStatus().name(), mine ? airport.getProposalNote() : null, mine,
                    user.canOperate() && scope.canOperate(airport.getAirportCode()),
                    count(local, ProposalStatus.PENDING), count(local, ProposalStatus.ACCEPTED),
                    count(local, ProposalStatus.REJECTED), count(local, ProposalStatus.EXECUTED)));
        }
        return result;
    }

    private static long count(List<ResolutionProposal> proposals, ProposalStatus status) {
        return proposals.stream().filter(p -> p.getStatus() == status).count();
    }

    private static void checkPage(int page, int size) {
        if (page < 0) {
            throw new InvalidRequestParameterException("page must be 0 or more");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InvalidRequestParameterException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
