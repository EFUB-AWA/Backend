package com.irion.irion_backend.domain.propertyAnalysis.service;

import com.irion.irion_backend.domain.analysis.entity.AnalysisRun;
import com.irion.irion_backend.domain.analysis.entity.AnalysisStatus;
import com.irion.irion_backend.domain.analysis.entity.PropertyAnalysis;
import com.irion.irion_backend.domain.industry.repository.IndustryRepository;
import com.irion.irion_backend.domain.property.entity.CandidateProperty;
import com.irion.irion_backend.domain.propertyAnalysis.dto.PropertyAnalysisDetailResponse.QuarterlyProfitPoint;
import com.irion.irion_backend.domain.propertyAnalysis.repository.PropertyAnalysisQueryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PropertyAnalysisQueryServiceTest {

    @ParameterizedTest
    @CsvSource({
            "A, 안정", "B, 주의", "C, 경고",
            "STABLE, 안정", "CAUTION, 주의", "WARNING, 경고",
            "안정, 안정", "주의, 주의", "경고, 경고",
            "' a ', 안정", "' b ', 주의", "' c ', 경고", "' cAuTiOn ', 주의",
            ",", "UNKNOWN,", "'   ',"
    })
    void detailReturnsDisplayGrade(String storedGrade, String expectedGrade) {
        var repository = mock(PropertyAnalysisQueryRepository.class);
        var service = new PropertyAnalysisQueryService(repository, mock(IndustryRepository.class), mock(ObjectMapper.class));
        var analysis = mock(PropertyAnalysis.class);
        var run = mock(AnalysisRun.class);
        when(repository.findByIdAndAnalysisRun_StartupCondition_User_Id(2L, 1L)).thenReturn(Optional.of(analysis));
        when(analysis.getAnalysisRun()).thenReturn(run);
        when(run.getStatus()).thenReturn(AnalysisStatus.COMPLETED);
        when(analysis.getCandidateProperty()).thenReturn(mock(CandidateProperty.class));
        when(analysis.getSafetyGrade()).thenReturn(storedGrade);

        var detail = service.getDetail(1L, 2L);
        assertEquals(expectedGrade, detail.summary().safetyGrade());
        assertEquals(List.of(), detail.quarterlyProfitForecast());
    }

    @Test
    void detailReturnsQuarterlyMonthlyAveragesFromStoredMonthlyForecast() {
        var repository = mock(PropertyAnalysisQueryRepository.class);
        var mapper = new ObjectMapper();
        var service = new PropertyAnalysisQueryService(repository, mock(IndustryRepository.class), mapper);
        var analysis = mock(PropertyAnalysis.class);
        var run = mock(AnalysisRun.class);
        var property = mock(CandidateProperty.class);
        var monthlyProfits = List.of(30L, 30L, 30L, 40L, 50L, 60L, -10L, -11L, -11L, 0L, 0L, 0L);
        var monthlyPoints = IntStream.rangeClosed(1, 12)
                .mapToObj(month -> Map.of("month", YearMonth.of(2027, month).toString(),
                        "operatingProfitWon", monthlyProfits.get(month - 1)))
                .toList();
        when(repository.findByIdAndAnalysisRun_StartupCondition_User_Id(2L, 1L)).thenReturn(Optional.of(analysis));
        when(analysis.getAnalysisRun()).thenReturn(run);
        when(analysis.getCandidateProperty()).thenReturn(property);
        when(analysis.getMonthlyOperatingProfit()).thenReturn(45L);
        when(property.getId()).thenReturn(3L);
        when(run.getStatus()).thenReturn(AnalysisStatus.COMPLETED);
        when(run.getAssumptionsSnapshot()).thenReturn(Map.of("propertyDisplayData",
                Map.of("3", Map.of("monthlyProfitForecast", monthlyPoints))));

        var detail = service.getDetail(1L, 2L);

        assertEquals(45L, detail.summary().monthlyOperatingProfit());
        assertFalse(mapper.valueToTree(detail).has("monthlyProfitForecast"));
        assertEquals(List.of(
                new QuarterlyProfitPoint("20271", "1분기", 30L),
                new QuarterlyProfitPoint("20272", "2분기", 50L),
                new QuarterlyProfitPoint("20273", "3분기", -11L),
                new QuarterlyProfitPoint("20274", "4분기", 0L)
        ), detail.quarterlyProfitForecast());

        var storedPoints = List.of(Map.of(
                "quarterCode", "20271", "quarterLabel", "1분기", "monthlyOperatingProfitWon", 90L));
        when(run.getAssumptionsSnapshot()).thenReturn(Map.of("propertyDisplayData",
                Map.of("3", Map.of("quarterlyProfitForecast", storedPoints, "monthlyProfitForecast", monthlyPoints))));
        assertEquals(List.of(new QuarterlyProfitPoint("20271", "1분기", 90L)),
                service.getDetail(1L, 2L).quarterlyProfitForecast());
    }
}
