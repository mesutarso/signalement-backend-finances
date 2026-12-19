package cd.gouv.finances.signalements.report.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import cd.gouv.finances.signalements.report.ReportProperties;
import cd.gouv.finances.signalements.report.ReportRejected;
import java.time.Duration;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class FacnoReportSourceTest {

    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9ZkAAAAASUVORK5CYII=");

    private static final String PAGE = """
            {
              "totalCount": 1,
              "pageSize": 10,
              "currentPage": 1,
              "totalPages": 1,
              "hasNext": false,
              "hasPrevious": false,
              "problems": [
                {
                  "uid": "signalement-001",
                  "title": "Facture non délivrée",
                  "probDesc": "Le commerçant n'a pas remis de facture.",
                  "reportedDateTime": "2026-10-19T10:30:00",
                  "invoiceProblemImages": [ { "uid": "image-001" } ],
                  "name": "Claire Mbuyi",
                  "email": "claire.mbuyi@exemple.cd",
                  "phone": "+243810000000",
                  "uidUser": "utilisateur-001"
                }
              ]
            }
            """;

    private MockRestServiceServer server;
    private FacnoReportSource source;
    private boolean stored;

    @BeforeEach
    void setUp() {
        stored = false;
        var builder = RestClient.builder().baseUrl("https://facno.test");
        server = MockRestServiceServer.bindTo(builder).build();
        StoredPhotoIndex index = (reportExternalId, photoExternalId) -> stored;
        source = new FacnoReportSource(builder.build(), new ReportProperties(
                false,
                new ReportProperties.Facno("https://facno.test", "test-key", Duration.ofSeconds(5))), index);
    }

    @Test
    void readsOneProblemAndDownloadsItsImage() {
        server.expect(requestTo(containsString("/GetProblems")))
                .andExpect(header("x-api-key", "test-key"))
                .andRespond(withSuccess(PAGE, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/GetImage/image-001")))
                .andRespond(withSuccess(PNG,
                        MediaType.parseMediaType("image/png;source=facno")));

        var page = source.read(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-11-01"), 1, 10);

        assertThat(page.last()).isTrue();
        assertThat(page.reports()).singleElement().satisfies(report -> {
            assertThat(report.externalId()).isEqualTo("signalement-001");
            assertThat(report.title()).isEqualTo("Facture non délivrée");
            assertThat(report.reporterEmail()).isEqualTo("claire.mbuyi@exemple.cd");
            assertThat(report.photos()).singleElement().satisfies(photo -> {
                assertThat(photo.externalId()).isEqualTo("image-001");
                assertThat(photo.contentType()).isEqualTo("image/png");
                assertThat(photo.content()).containsExactly(PNG);
            });
        });
        server.verify();
    }

    @Test
    void keepsAPhotoAlreadyStored() {
        stored = true;
        server.expect(requestTo(containsString("/GetProblems")))
                .andRespond(withSuccess(PAGE, MediaType.APPLICATION_JSON));

        var page = source.read(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-11-01"), 1, 10);

        assertThat(page.reports()).singleElement().satisfies(report ->
                assertThat(report.photos()).singleElement().satisfies(photo -> {
                    assertThat(photo.alreadyStored()).isTrue();
                    assertThat(photo.content()).isEmpty();
                }));
        server.verify();
    }

    @Test
    void rejectsAnUnavailableSource() {
        server.expect(requestTo(containsString("/GetProblems")))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> source.read(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-11-01"), 1, 10))
                .isInstanceOf(ReportRejected.class);
    }
    @Test
    void opensTheCircuitAfterRepeatedFailuresWithoutCallingTheApiAgain() {
        server.expect(org.springframework.test.web.client.ExpectedCount.times(5), requestTo(containsString("/GetProblems")))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        for (int attempt = 0; attempt < 5; attempt++) {
            assertThatThrownBy(() -> source.read(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-06"), 1, 10))
                    .isInstanceOf(ReportRejected.class).hasMessage("source");
        }
        assertThatThrownBy(() -> source.read(LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-06"), 1, 10))
                .isInstanceOf(ReportRejected.class).hasMessage("circuit-open");
        server.verify();
    }

    @Test
    void targetedRecoveryChecksTheReturnedIdentityBeforeReadingImages() {
        server.expect(requestTo("https://facno.test/GetProblem/r1"))
                .andRespond(withSuccess("{\"uid\":\"other\",\"invoiceProblemImages\":[\"p1\"]}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> source.fetchPhotos("r1")).isInstanceOf(ReportRejected.class);
        server.verify();
    }

    @Test
    void targetedRecoveryUsesOnlyTheDetailAndItsMissingPhotos() {
        server.expect(requestTo("https://facno.test/GetProblem/r1"))
                .andExpect(header("x-api-key", "test-key"))
                .andRespond(withSuccess("{\"uid\":\"r1\",\"invoiceProblemImages\":[\"p1\"]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://facno.test/GetImage/p1"))
                .andRespond(withSuccess(PNG, MediaType.APPLICATION_OCTET_STREAM));
        assertThat(source.fetchPhotos("r1").getFirst().content()).containsExactly(PNG);
        server.verify();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "heif.test", matches = "true")
    void importsHeicAndRecoversHeifEvenWhenTheTypeIsWrong() throws Exception {
        var heic = getClass().getResourceAsStream("/photos/grid.heic").readAllBytes();
        var heif = heic.clone();
        System.arraycopy("mif1".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, heif, 8, 4);
        server.expect(requestTo(containsString("/GetProblems"))).andRespond(withSuccess(PAGE, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://facno.test/GetImage/image-001"))
                .andRespond(withSuccess(heic, MediaType.IMAGE_JPEG));
        server.expect(requestTo("https://facno.test/GetProblem/r1"))
                .andRespond(withSuccess("{\"uid\":\"r1\",\"invoiceProblemImages\":[\"p1\",\"p2\"]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://facno.test/GetImage/p1"))
                .andRespond(withSuccess("data:image/heif;base64," + java.util.Base64.getEncoder().encodeToString(heif), MediaType.TEXT_PLAIN));
        server.expect(requestTo("https://facno.test/GetImage/p2"))
                .andRespond(withSuccess(java.util.Arrays.copyOf(heic, 40), MediaType.APPLICATION_OCTET_STREAM));
        var imported = source.read(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 1), 1, 10)
                .reports().getFirst().photos().getFirst();
        var recovered = source.fetchPhotos("r1");
        for (var photo : java.util.List.of(imported, recovered.getFirst())) {
            assertThat(photo.contentType()).isEqualTo("image/jpeg");
            var image = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(photo.content()));
            assertThat(image.getWidth()).isEqualTo(256);
            assertThat(image.getHeight()).isEqualTo(256);
        }
        assertThat(recovered.getLast().content()).isEmpty();
        assertThat(recovered.getLast().failure()).isEqualTo("heif");
        assertThat(imported.heifOriginal()).isEqualTo(heic);
        assertThat(recovered.getFirst().heifOriginal()).isEqualTo(heif);
        server.verify();
    }

    @Test
    void refusesDisguisedAndOversizedFilesWithoutLosingTheOtherPhotos() {
        server.expect(requestTo("https://facno.test/GetProblem/r1"))
                .andRespond(withSuccess("{\"uid\":\"r1\",\"invoiceProblemImages\":[\"p1\",\"p2\",\"p3\"]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://facno.test/GetImage/p1"))
                .andRespond(withSuccess("<svg>invalid</svg>", MediaType.IMAGE_PNG));
        server.expect(requestTo("https://facno.test/GetImage/p2"))
                .andRespond(withSuccess(java.util.Arrays.copyOf(PNG, InvoiceImage.MAX_BYTES + 1), MediaType.IMAGE_PNG));
        server.expect(requestTo("https://facno.test/GetImage/p3"))
                .andRespond(withSuccess("data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(PNG), MediaType.TEXT_PLAIN));
        var photos = source.fetchPhotos("r1");
        assertThat(photos.get(0).content()).isEmpty();
        assertThat(photos.get(0).failure()).isEqualTo("invalid");
        assertThat(photos.get(1).content()).isEmpty();
        assertThat(photos.get(1).failure()).isEqualTo("oversized");
        assertThat(photos.get(2).content()).containsExactly(PNG);
        server.verify();
    }
}
