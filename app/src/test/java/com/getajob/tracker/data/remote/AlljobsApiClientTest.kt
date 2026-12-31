package com.getajob.tracker.data.remote

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class AlljobsApiClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: AlljobsApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = AlljobsApiClient(
            baseApiUrl = server.url("/api/v1").toString(),
            maxPages = 3
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test(expected = AlljobsApiException.InvalidResponse::class)
    fun rejectsHttp200PlainText404Quirk() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .body("404 Not Found!")
                .build()
        )
        client.fetchSearchPage(page = 1)
    }

    @Test(expected = AlljobsApiException.InvalidResponse::class)
    fun rejectsHttp200JsonWithNonSuccessEnvelope() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .body("""{"status":"error","statusCode":400,"govtJobs":[]}""")
                .build()
        )
        client.fetchSearchPage(page = 1)
    }

    @Test
    fun parsesQuirksNullablesShortNameTrimAndHttpSubpathUrl() = runTest {
        val body = """
            {
              "status": "success",
              "statusCode": 200,
              "message": {"en": "ok", "bn": "ঠিক"},
              "totalPrivateJob": 0,
              "count": 2,
              "govtJobs": [
                {
                  "job_primary_id": 15684,
                  "job_title": "Surveyor",
                  "job_title_bn": "সার্ভেয়ার",
                  "job_id": "GJOB15684",
                  "job_type": 1,
                  "vacancy": "302",
                  "vacancy_not_specific": false,
                  "application_site_url": "http://lged.teletalk.com.bd/lged2026/",
                  "published_date": "2026-12-13T04:00:00.000Z",
                  "deadline_date": "2027-01-12T11:00:00.000Z",
                  "org_name": "Ministry Of Land( MINLANDIR)",
                  "org_name_bn": null,
                  "short_name": " MINLANDIR",
                  "short_code": "MINLANDIR",
                  "industry_type_id": null,
                  "industry_title": null
                },
                {
                  "job_primary_id": 15999,
                  "job_title": "Specialist",
                  "job_title_bn": null,
                  "vacancy": "12",
                  "vacancy_not_specific": true,
                  "application_site_url": "https://biwta.teletalk.com.bd/",
                  "org_name": "BIWTA",
                  "org_name_bn": null,
                  "short_name": "  BIWTA  "
                }
              ]
            }
        """.trimIndent()

        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json; charset=utf-8")
                .body(body)
                .build()
        )

        val posts = client.fetchAllPublishedGovtJobs()
        assertEquals(2, posts.size)

        val first = posts[0]
        assertEquals("15684", first.postPrimaryId)
        assertEquals("MINLANDIR", first.shortName)
        assertEquals(302, first.parsedVacancy)
        assertEquals("http://lged.teletalk.com.bd/lged2026/", first.applicationUrl)

        val second = posts[1]
        assertEquals("BIWTA", second.shortName)
        assertNull(second.parsedVacancy)
    }

    @Test
    fun paginatesUntilEmptyOrMaxPagesCap() = runTest {
        fun pageJson(id: Int, count: Int) = """
            {"status":"success","statusCode":200,"count":$count,"govtJobs":[
              {"job_primary_id":$id,"job_title":"Post $id","vacancy":"10","org_name":"Org $id"}
            ]}
        """.trimIndent()

        repeat(4) { idx ->
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body(pageJson(id = idx + 1, count = 100))
                    .build()
            )
        }

        // maxPages = 3 in setUp()
        val posts = client.fetchAllPublishedGovtJobs()
        assertEquals(3, posts.size)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun fetchesPublicDetailsAndResolvesMediaUrl() = runTest {
        val body = """
            {
              "status": "success",
              "statusCode": 200,
              "details": {
                "id": 15684,
                "job_title": "Surveyor",
                "vacancy": "302",
                "advertisement_no": "31.00.0000.000.046.11.0034.26.794",
                "advertisement_file": "public/uploads/governments/jobs/advertisement-1797135352658.pdf",
                "vacancy_not_specific": false
              }
            }
        """.trimIndent()

        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(body)
                .build()
        )

        val details = client.fetchPublicDetails(15684L)
        assertEquals("31.00.0000.000.046.11.0034.26.794", details.advertisementNo)
        assertEquals(
            "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/advertisement-1797135352658.pdf",
            AlljobsMediaHelper.resolveUrl(details.advertisementFile)
        )
        assertNull(AlljobsMediaHelper.resolveUrl("   "))
    }
}
