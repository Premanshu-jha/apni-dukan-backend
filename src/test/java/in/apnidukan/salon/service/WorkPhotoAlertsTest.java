package in.apnidukan.salon.service;

import in.apnidukan.common.jobs.JobLeases;
import in.apnidukan.common.notify.TeamEmails;
import in.apnidukan.common.notify.TeamEmails.Sent;
import in.apnidukan.salon.domain.PhotoReport;
import in.apnidukan.salon.repo.WorkPhotoStore;
import in.apnidukan.salon.repo.WorkPhotoStore.Report;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A server that stops while it writes to our team loses no report (Siddharth's N7): told is what the email told. */
class WorkPhotoAlertsTest {

    private static final Instant NOW = Instant.parse("2026-12-30T06:30:00Z");
    private final WorkPhotoStore photos = mock(WorkPhotoStore.class);
    private final TeamEmails emails = mock(TeamEmails.class);
    private final WorkPhotoAlerts alerts = new WorkPhotoAlerts(photos, mock(WorkPhotoReports.class), emails, mock(JobLeases.class),
            Clock.fixed(NOW, ZoneOffset.UTC), true);
    private final List<Report> one = List.of(new Report(UUID.randomUUID(), UUID.randomUUID(), PhotoReport.UNDER_18, true, NOW, false,
            WorkPhotoStore.How.APP, null));

    @Test
    void aReportIsToldOnlyAfterItsEmailWent() {
        when(photos.untold(anyInt())).thenReturn(one);
        when(emails.toSuperAdmins(anyString(), anyString())).thenReturn(new Sent(2, 1));
        alerts.email();
        InOrder order = inOrder(emails, photos);
        order.verify(emails).toSuperAdmins(anyString(), anyString());
        order.verify(photos).told(one, NOW);
    }

    @Test
    void oneWhoseEmailReachedNobodyIsToldAgainNextTime() {
        when(photos.untold(anyInt())).thenReturn(one);
        when(emails.toSuperAdmins(anyString(), anyString())).thenReturn(new Sent(2, 0));
        alerts.email();
        verify(photos, never()).told(eq(one), any());
    }
}
