package com.hotel.syncmonitor.service;

import com.hotel.syncmonitor.domain.entity.Reservation;
import com.hotel.syncmonitor.domain.entity.Room;
import com.hotel.syncmonitor.domain.entity.RoomAssignment;
import com.hotel.syncmonitor.domain.enums.AssignmentStatus;
import com.hotel.syncmonitor.domain.enums.PmsSyncStatus;
import com.hotel.syncmonitor.domain.enums.RoomStatus;
import com.hotel.syncmonitor.dto.AssignmentPlanDto;
import com.hotel.syncmonitor.repository.ReservationRepository;
import com.hotel.syncmonitor.repository.RoomAssignmentRepository;
import com.hotel.syncmonitor.repository.RoomRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Auto-assigns a room to a reservation, reshuffling pre-arrival assignments
 * within the same room type when necessary so that every guest stays in a
 * single room from check-in to check-out.
 *
 * <p>Algorithm: Constrained Interval Graph Coloring (greedy).
 * <ul>
 *   <li>Each room of a given type is a "track" (timeline of intervals).</li>
 *   <li>Already-checked-in assignments are <b>locked</b> to their current room.</li>
 *   <li>Pre-arrival assignments + the target reservation form the
 *       <b>movable pool</b>, placed so that as few pre-arrival guests move as
 *       possible: move sets of size 0, 1, 2, ... are tried in turn, keeping
 *       everyone else in place. Beyond the search limits the pool is
 *       re-placed greedily.</li>
 *   <li>For each reservation (sorted by check-in date) we pick the room whose
 *       most recent occupied checkout is closest to this check-in
 *       (= minimum gap), maximizing back-to-back utilization.</li>
 * </ul>
 *
 * <p>Time complexity: O(N · R) where N = reservations of this type and
 * R = rooms of this type. For hotel-scale data (hundreds), this is trivial.</p>
 */
@Service
public class AutoAssignmentService {

    private final ReservationRepository reservationRepository;
    private final RoomRepository roomRepository;
    private final RoomAssignmentRepository roomAssignmentRepository;
    private final SyncLogService syncLogService;
    private final Clock clock;

    public AutoAssignmentService(ReservationRepository reservationRepository,
                                  RoomRepository roomRepository,
                                  RoomAssignmentRepository roomAssignmentRepository,
                                  SyncLogService syncLogService,
                                  Clock clock) {
        this.reservationRepository = reservationRepository;
        this.roomRepository = roomRepository;
        this.roomAssignmentRepository = roomAssignmentRepository;
        this.syncLogService = syncLogService;
        this.clock = clock;
    }

    /** Compute a plan without persisting anything. */
    @Transactional(readOnly = true)
    public AssignmentPlanDto preview(Long reservationId) {
        Reservation target = loadAndValidate(reservationId);
        return computePlan(target, LocalDate.now(clock));
    }

    /** Compute a plan and, if feasible, persist all changes atomically. */
    @Transactional
    public AssignmentPlanDto commit(Long reservationId) {
        Reservation target = loadAndValidate(reservationId);
        LocalDate today = LocalDate.now(clock);
        AssignmentPlanDto plan = computePlan(target, today);

        if (!plan.feasible()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, plan.message());
        }

        applyPlan(target, plan, today);
        syncLogService.record(target.getChannel(), target.getExternalReservationId(),
                "AUTO_ASSIGNED",
                "Auto-assigned via reshuffle. Moved " + plan.movedPlacements().size()
                        + " existing assignment(s).");
        return plan;
    }

    // ---------- internals ----------

    private Reservation loadAndValidate(Long reservationId) {
        Reservation r = reservationRepository.findById(reservationId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Reservation not found: " + reservationId));

        if (r.getPmsSyncStatus() != PmsSyncStatus.IMPORTED_TO_PMS
                && r.getPmsSyncStatus() != PmsSyncStatus.ACKNOWLEDGED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Auto-assign requires PMS import. Current status: " + r.getPmsSyncStatus());
        }

        boolean alreadyAssigned = !roomAssignmentRepository
                .findByReservationIdAndAssignmentStatus(reservationId, AssignmentStatus.ASSIGNED)
                .isEmpty();
        if (alreadyAssigned) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Reservation already has an assigned room.");
        }
        return r;
    }

    private AssignmentPlanDto computePlan(Reservation target, LocalDate today) {
        // All active rooms of the type are candidates; capacity is checked per
        // reservation during placement, since moved guests have their own party size.
        List<Room> rooms = roomRepository.findByRoomTypeAndStatus(target.getRoomType(), RoomStatus.ACTIVE);

        if (rooms.stream().noneMatch(rm -> rm.getCapacity() >= target.getGuestCount())) {
            return new AssignmentPlanDto(false, target.getId(), target.getRoomType(),
                    List.of(), List.of(),
                    "No active rooms of type " + target.getRoomType()
                            + " with capacity ≥ " + target.getGuestCount() + ".");
        }

        List<RoomAssignment> active = roomAssignmentRepository
                .findActiveByRoomType(target.getRoomType(), today);

        // 1) Lock already-checked-in assignments to their current rooms.
        Map<Long, List<Interval>> tracks = new HashMap<>();
        for (Room rm : rooms) tracks.put(rm.getId(), new ArrayList<>());

        List<RoomAssignment> movable = new ArrayList<>();
        for (RoomAssignment a : active) {
            if (a.getAssignedCheckIn().isAfter(today)) {
                movable.add(a);
            } else {
                // locked: occupant already in the room
                tracks.computeIfAbsent(a.getRoom().getId(), k -> new ArrayList<>())
                        .add(Interval.locked(a));
            }
        }

        // 2) Pool = pre-arrival movable + target. Sort by check-in date.
        List<Item> pool = new ArrayList<>();
        for (RoomAssignment a : movable) {
            pool.add(new Item(a.getReservation(), a));
        }
        pool.add(new Item(target, null));
        pool.sort(Comparator.comparing(it -> it.reservation().getCheckInDate()));

        // 3) Move as few pre-arrival guests as possible (0, then 1, 2, ... up to
        //    MAX_OPTIONAL_MOVES); fall back to a full greedy reshuffle beyond that.
        Map<Long, Long> assignedRoomByReservation = placeWithFewestMoves(pool, rooms, tracks);
        if (assignedRoomByReservation == null) {
            // Greedy reshuffle: prefer the room whose most recent prior checkout
            // is closest to this check-in (minimum gap → maximum utilization).
            assignedRoomByReservation = new HashMap<>();
            for (Item it : pool) {
                Reservation r = it.reservation();
                Room best = pickRoom(r, rooms, tracks);
                if (best == null) {
                    return new AssignmentPlanDto(false, target.getId(), target.getRoomType(),
                            List.of(), List.of(),
                            "No feasible placement even with reshuffle for reservation "
                                    + r.getExternalReservationId() + ".");
                }
                assignedRoomByReservation.put(r.getId(), best.getId());
                tracks.get(best.getId()).add(Interval.proposed(r));
            }
        }

        // 4) Build the plan: classify each placement as NEW / MOVED / UNCHANGED.
        Map<Long, Room> roomById = new HashMap<>();
        for (Room rm : rooms) roomById.put(rm.getId(), rm);

        List<AssignmentPlanDto.Placement> placements = new ArrayList<>();
        List<AssignmentPlanDto.Placement> moved = new ArrayList<>();

        for (Item it : pool) {
            Reservation r = it.reservation();
            Long newRoomId = assignedRoomByReservation.get(r.getId());
            Room newRoom = roomById.get(newRoomId);

            String change;
            String previousRoomNumber = null;
            if (it.existing() == null) {
                change = "NEW";
            } else if (!it.existing().getRoom().getId().equals(newRoomId)) {
                change = "MOVED";
                previousRoomNumber = it.existing().getRoom().getRoomNumber();
            } else {
                change = "UNCHANGED";
            }

            AssignmentPlanDto.Placement p = new AssignmentPlanDto.Placement(
                    r.getId(), r.getExternalReservationId(), r.getGuestName(),
                    newRoom.getId(), newRoom.getRoomNumber(),
                    r.getCheckInDate(), r.getCheckOutDate(),
                    change, previousRoomNumber
            );
            placements.add(p);
            if ("MOVED".equals(change)) moved.add(p);
        }

        // Also emit locked (already checked-in) placements so the UI can show full state.
        for (RoomAssignment a : active) {
            if (a.getAssignedCheckIn().isAfter(today)) continue;
            Room rm = a.getRoom();
            placements.add(new AssignmentPlanDto.Placement(
                    a.getReservation().getId(),
                    a.getReservation().getExternalReservationId(),
                    a.getReservation().getGuestName(),
                    rm.getId(), rm.getRoomNumber(),
                    a.getAssignedCheckIn(), a.getAssignedCheckOut(),
                    "LOCKED", null
            ));
        }

        return new AssignmentPlanDto(true, target.getId(), target.getRoomType(),
                placements, moved,
                moved.isEmpty()
                        ? "Assignable without moving anyone."
                        : "Assignable. " + moved.size() + " pre-arrival assignment(s) will move.");
    }

    private void applyPlan(Reservation target, AssignmentPlanDto plan, LocalDate today) {
        Map<Long, Room> roomById = new HashMap<>();
        for (Room rm : roomRepository.findByRoomTypeAndStatus(target.getRoomType(), RoomStatus.ACTIVE)) {
            roomById.put(rm.getId(), rm);
        }

        // Existing pre-arrival assignments keyed by reservation id.
        Map<Long, RoomAssignment> existingByReservation = new HashMap<>();
        for (RoomAssignment a : roomAssignmentRepository.findActiveByRoomType(target.getRoomType(), today)) {
            if (a.getAssignedCheckIn().isAfter(today)) {
                existingByReservation.put(a.getReservation().getId(), a);
            }
        }

        for (AssignmentPlanDto.Placement p : plan.placements()) {
            if ("LOCKED".equals(p.change()) || "UNCHANGED".equals(p.change())) continue;

            if ("MOVED".equals(p.change())) {
                RoomAssignment a = existingByReservation.get(p.reservationId());
                if (a == null) continue; // defensive
                a.setRoom(roomById.get(p.roomId()));
                roomAssignmentRepository.save(a);
            } else if ("NEW".equals(p.change())) {
                RoomAssignment a = new RoomAssignment();
                a.setReservation(target);
                a.setRoom(roomById.get(p.roomId()));
                a.setAssignedCheckIn(p.checkInDate());
                a.setAssignedCheckOut(p.checkOutDate());
                a.setAssignmentStatus(AssignmentStatus.ASSIGNED);
                roomAssignmentRepository.save(a);
            }
        }
    }

    // ----- timeline helpers -----

    private record Item(Reservation reservation, RoomAssignment existing) {}

    /** Largest number of optional moves searched exhaustively before the greedy fallback. */
    static final int MAX_OPTIONAL_MOVES = 3;
    /** Cap on candidate move sets evaluated, so large pools cannot blow up the search. */
    static final int MAX_EVALUATIONS = 20_000;

    /**
     * Searches move sets in increasing size and returns the placement with the
     * fewest actual moves at the first size that works, or null if none does
     * within the limits. Guests whose room can no longer hold them (inactive,
     * too small) always move.
     */
    private static Map<Long, Long> placeWithFewestMoves(List<Item> pool, List<Room> rooms,
                                                        Map<Long, List<Interval>> tracks) {
        Set<Long> forced = new HashSet<>();
        List<Item> optional = new ArrayList<>();
        for (Item it : pool) {
            if (it.existing() == null) continue;
            Room current = it.existing().getRoom();
            if (!tracks.containsKey(current.getId())
                    || current.getCapacity() < it.reservation().getGuestCount()) {
                forced.add(it.reservation().getId());
            } else {
                optional.add(it);
            }
        }

        int evaluations = 0;
        for (int k = 0; k <= Math.min(MAX_OPTIONAL_MOVES, optional.size()); k++) {
            Map<Long, Long> best = null;
            int bestMoves = Integer.MAX_VALUE;
            for (List<Item> combo : combinations(optional, k)) {
                if (++evaluations > MAX_EVALUATIONS) return null;
                Set<Long> moving = new HashSet<>(forced);
                for (Item it : combo) moving.add(it.reservation().getId());
                Map<Long, Long> placed = placeMoving(pool, moving, rooms, copy(tracks));
                if (placed == null) continue;
                int moves = countMoves(pool, placed);
                if (moves < bestMoves) {
                    bestMoves = moves;
                    best = placed;
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /** Keeps every guest not in {@code moving} in their room, then places the rest greedily. */
    private static Map<Long, Long> placeMoving(List<Item> pool, Set<Long> moving,
                                               List<Room> rooms, Map<Long, List<Interval>> tracks) {
        Map<Long, Long> chosen = new HashMap<>();
        for (Item it : pool) {
            Reservation r = it.reservation();
            if (it.existing() == null || moving.contains(r.getId())) continue;
            Long roomId = it.existing().getRoom().getId();
            List<Interval> timeline = tracks.get(roomId);
            if (overlapsAny(timeline, r.getCheckInDate(), r.getCheckOutDate())) return null;
            chosen.put(r.getId(), roomId);
            timeline.add(Interval.proposed(r));
        }
        for (Item it : pool) {
            Reservation r = it.reservation();
            if (chosen.containsKey(r.getId())) continue;
            Room best = pickRoom(r, rooms, tracks);
            if (best == null) return null;
            chosen.put(r.getId(), best.getId());
            tracks.get(best.getId()).add(Interval.proposed(r));
        }
        return chosen;
    }

    private static int countMoves(List<Item> pool, Map<Long, Long> chosen) {
        int moves = 0;
        for (Item it : pool) {
            if (it.existing() != null
                    && !it.existing().getRoom().getId().equals(chosen.get(it.reservation().getId()))) {
                moves++;
            }
        }
        return moves;
    }

    /** All k-element subsets of {@code items}, in index order. */
    private static <T> List<List<T>> combinations(List<T> items, int k) {
        List<List<T>> result = new ArrayList<>();
        collect(items, k, 0, new ArrayList<>(), result);
        return result;
    }

    private static <T> void collect(List<T> items, int k, int start, List<T> current, List<List<T>> out) {
        if (current.size() == k) {
            out.add(new ArrayList<>(current));
            return;
        }
        for (int i = start; i <= items.size() - (k - current.size()); i++) {
            current.add(items.get(i));
            collect(items, k, i + 1, current, out);
            current.remove(current.size() - 1);
        }
    }

    private static Room pickRoom(Reservation r, List<Room> rooms, Map<Long, List<Interval>> tracks) {
        Room best = null;
        long bestGap = Long.MAX_VALUE;
        for (Room rm : rooms) {
            if (rm.getCapacity() < r.getGuestCount()) continue;
            List<Interval> timeline = tracks.get(rm.getId());
            if (overlapsAny(timeline, r.getCheckInDate(), r.getCheckOutDate())) continue;
            long gap = gapBefore(timeline, r.getCheckInDate());
            if (gap < bestGap) {
                bestGap = gap;
                best = rm;
            }
        }
        return best;
    }

    private static Map<Long, List<Interval>> copy(Map<Long, List<Interval>> tracks) {
        Map<Long, List<Interval>> copy = new HashMap<>();
        tracks.forEach((roomId, timeline) -> copy.put(roomId, new ArrayList<>(timeline)));
        return copy;
    }

    private static boolean overlapsAny(List<Interval> timeline, LocalDate checkIn, LocalDate checkOut) {
        if (timeline == null) return false;
        for (Interval iv : timeline) {
            // back-to-back (checkout == next checkin) does NOT overlap
            if (iv.checkIn().isBefore(checkOut) && iv.checkOut().isAfter(checkIn)) return true;
        }
        return false;
    }

    private static long gapBefore(List<Interval> timeline, LocalDate checkIn) {
        if (timeline == null || timeline.isEmpty()) return Long.MAX_VALUE / 2;
        long best = Long.MAX_VALUE / 2;
        for (Interval iv : timeline) {
            if (!iv.checkOut().isAfter(checkIn)) {
                long gap = checkIn.toEpochDay() - iv.checkOut().toEpochDay();
                if (gap < best) best = gap;
            }
        }
        return best;
    }

    private record Interval(LocalDate checkIn, LocalDate checkOut, boolean locked) {
        static Interval locked(RoomAssignment a) {
            return new Interval(a.getAssignedCheckIn(), a.getAssignedCheckOut(), true);
        }
        static Interval proposed(Reservation r) {
            return new Interval(r.getCheckInDate(), r.getCheckOutDate(), false);
        }
    }
}
