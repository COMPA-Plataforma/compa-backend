package com.compa.service;

import com.compa.exception.ResourceNotFoundException;
import com.compa.model.*;
import com.compa.repository.*;
import com.compa.enums.PlanStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

@Service
public class AdherenceService {

    private final AdherenceSnapshotRepository snapshotRepository;
    private final DailyCheckInRepository checkInRepository;
    private final HabitPlanRepository habitPlanRepository;
    private final EstudianteRepository estudianteRepository;
    private final TaskCheckInRepository taskCheckInRepository;

    public AdherenceService(
            AdherenceSnapshotRepository snapshotRepository,
            DailyCheckInRepository checkInRepository,
            HabitPlanRepository habitPlanRepository,
            EstudianteRepository estudianteRepository,
            TaskCheckInRepository taskCheckInRepository) {
        this.snapshotRepository = snapshotRepository;
        this.checkInRepository = checkInRepository;
        this.habitPlanRepository = habitPlanRepository;
        this.estudianteRepository = estudianteRepository;
        this.taskCheckInRepository = taskCheckInRepository;
    }

    @Transactional
    public AdherenceSnapshot calculateAndSave(Long estudianteId) {
        Estudiante estudiante = estudianteRepository.findById(estudianteId)
                .orElseThrow(() -> new ResourceNotFoundException("Estudiante", estudianteId));

        LocalDate today = LocalDate.now();

        double weeklyCompliance = calculateCompliance(estudianteId, today.minusDays(6), today);
        double monthlyCompliance = calculateCompliance(estudianteId, today.minusDays(29), today);
        int streak = calculateStreak(estudianteId);
        double consistency = calculateConsistency(estudianteId, today.minusDays(13), today);

        AdherenceSnapshot snapshot = snapshotRepository
                .findByEstudianteAndSnapshotDate(estudiante, today)
                .orElse(new AdherenceSnapshot());

        snapshot.setEstudiante(estudiante);
        snapshot.setSnapshotDate(today);
        snapshot.setWeeklyCompliance(weeklyCompliance);
        snapshot.setMonthlyCompliance(monthlyCompliance);
        snapshot.setCurrentStreak(streak);
        snapshot.setConsistency(consistency);

        return snapshotRepository.save(snapshot);
    }

    // Cumplimiento = tareas cumplidas / tareas programadas en el plan para esa ventana.
    // Antes se dividía por las tareas reportadas, por eso salía 100% con pocos check-ins.
    private double calculateCompliance(Long estudianteId, LocalDate from, LocalDate to) {
        long scheduled = countScheduledTasks(estudianteId, from, to);
        if (scheduled == 0) return 0.0;

        List<DailyCheckIn> checkIns = checkInRepository
                .findByEstudianteIdAndCheckInDateBetween(estudianteId, from, to);

        long completedTasks = 0;
        for (DailyCheckIn checkIn : checkIns) {
            completedTasks += taskCheckInRepository.findByCheckInId(checkIn.getId())
                    .stream()
                    .filter(TaskCheckIn::isCompleted)
                    .count();
        }

        // Tope de 100% por si hay más check-ins que tareas programadas
        double pct = Math.min(100.0, completedTasks * 100.0 / scheduled);
        return Math.round(pct * 10.0) / 10.0;
    }

    // Cuenta cuántas tareas le tocaban al estudiante entre dos fechas, según sus planes
    private long countScheduledTasks(Long estudianteId, LocalDate from, LocalDate to) {
        long total = 0;

        for (HabitPlan plan : habitPlanRepository.findByEstudianteId(estudianteId)) {
            // Solo cuenta los días en que el plan estuvo vigente
            LocalDate start = from.isAfter(plan.getStartDate()) ? from : plan.getStartDate();
            LocalDate finish = (plan.getEndDate() != null && plan.getEndDate().isBefore(to))
                    ? plan.getEndDate() : to;
            if (start.isAfter(finish)) continue;

            long days = java.time.temporal.ChronoUnit.DAYS.between(start, finish) + 1;

            for (HabitTask task : plan.getTasks()) {
                List<String> specific = task.getSpecificDays();

                if (specific != null && !specific.isEmpty()) {
                    // Tarea con días fijos: cuenta cada día de la ventana que coincida
                    for (LocalDate d = start; !d.isAfter(finish); d = d.plusDays(1)) {
                        String raw = d.getDayOfWeek()
                                .getDisplayName(java.time.format.TextStyle.FULL, new Locale("es", "CO"));
                        String dayName = raw.substring(0, 1).toUpperCase() + raw.substring(1);
                        if (specific.contains(dayName)) total++;
                    }
                } else if (task.getWeeklyGoal() != null) {
                    // Tarea con meta semanal: se reparte según los días de la ventana
                    total += Math.round(task.getWeeklyGoal() * days / 7.0);
                }
            }
        }
        return total;
    }

    private int calculateStreak(Long estudianteId) {
        List<DailyCheckIn> checkIns = checkInRepository
                .findByEstudianteIdOrderByCheckInDateDesc(estudianteId);

        if (checkIns.isEmpty()) return 0;

        int streak = 0;
        LocalDate expected = LocalDate.now();

        for (DailyCheckIn checkIn : checkIns) {
            if (!checkIn.getCheckInDate().equals(expected)) break;

            List<TaskCheckIn> taskCheckIns = taskCheckInRepository
                    .findByCheckInId(checkIn.getId());

            if (taskCheckIns.isEmpty()) break;

            long completed = taskCheckIns.stream()
                    .filter(TaskCheckIn::isCompleted).count();
            double pct = completed * 100.0 / taskCheckIns.size();

            if (pct >= 80.0) {
                streak++;
                expected = expected.minusDays(1);
            } else {
                break;
            }
        }
        return streak;
    }

    // Consistencia = de los días con tareas programadas, en cuántos hizo check-in (últimos 14 días).
    private double calculateConsistency(Long estudianteId, LocalDate from, LocalDate to) {
        Set<LocalDate> scheduledDays = getScheduledDays(estudianteId, from, to);
        if (scheduledDays.isEmpty()) return 0.0;

        long reported = checkInRepository
                .findByEstudianteIdAndCheckInDateBetween(estudianteId, from, to)
                .stream()
                .map(DailyCheckIn::getCheckInDate)
                .filter(scheduledDays::contains)
                .distinct()
                .count();

        double pct = Math.min(100.0, reported * 100.0 / scheduledDays.size());
        return Math.round(pct * 10.0) / 10.0;
    }

    // Días de la ventana en los que el estudiante tenía al menos una tarea programada
    private Set<LocalDate> getScheduledDays(Long estudianteId, LocalDate from, LocalDate to) {
        Set<LocalDate> days = new HashSet<>();

        for (HabitPlan plan : habitPlanRepository.findByEstudianteId(estudianteId)) {
            LocalDate start = from.isAfter(plan.getStartDate()) ? from : plan.getStartDate();
            LocalDate finish = (plan.getEndDate() != null && plan.getEndDate().isBefore(to))
                    ? plan.getEndDate() : to;

            for (LocalDate d = start; !d.isAfter(finish); d = d.plusDays(1)) {
                String raw = d.getDayOfWeek()
                        .getDisplayName(java.time.format.TextStyle.FULL, new Locale("es", "CO"));
                String dayName = raw.substring(0, 1).toUpperCase() + raw.substring(1);

                for (HabitTask task : plan.getTasks()) {
                    List<String> specific = task.getSpecificDays();
                    // Si la tarea no tiene días fijos (solo meta semanal), cualquier día cuenta
                    if (specific == null || specific.isEmpty() || specific.contains(dayName)) {
                        days.add(d);
                        break;
                    }
                }
            }
        }
        return days;
    }

    public AdherenceSnapshot getLatestSnapshot(Long estudianteId) {
        Estudiante estudiante = estudianteRepository.findById(estudianteId)
                .orElseThrow(() -> new ResourceNotFoundException("Estudiante", estudianteId));
        return snapshotRepository
                .findByEstudianteOrderBySnapshotDateDesc(estudiante)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("No hay métricas calculadas aún"));
    }

    public List<AdherenceSnapshot> getAllSnapshots(Long estudianteId) {
        Estudiante estudiante = estudianteRepository.findById(estudianteId)
                .orElseThrow(() -> new ResourceNotFoundException("Estudiante", estudianteId));
        return snapshotRepository.findByEstudianteOrderBySnapshotDateDesc(estudiante);
    }
}