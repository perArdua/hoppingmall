package com.hoppingmall.payment.config

import com.hoppingmall.common.time.ServiceTimeZone
import com.hoppingmall.payment.support.MySqlContainerSupport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DisplayNameGeneration
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.DefaultBootstrapContext
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.Date
import java.sql.Timestamp
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone

@DisplayName("UTC 컨테이너에서 뜬 서비스가 docker·k8s 프로필 연결로 다루는 시각")
@DisplayNameGeneration(ReplaceUnderscores::class)
class ServiceTimeZoneJdbcMySqlTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @AfterEach
    fun restoreTimeZone() {
        TimeZone.setDefault(originalTimeZone)
    }

    private fun startServiceInUtcContainer() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        ServiceTimeZone.apply()
    }

    private fun profileJdbc(profile: String): JdbcTemplate {
        val environment = StandardEnvironment()
        environment.propertySources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
        ConfigDataEnvironmentPostProcessor.applyTo(
            environment,
            DefaultResourceLoader(),
            DefaultBootstrapContext(),
            listOf(profile)
        )
        val query = environment.getProperty("spring.datasource.url")!!.substringAfter("?")
        return JdbcTemplate(
            DriverManagerDataSource(
                MySqlContainerSupport.jdbcUrl(DATABASE) + "&" + query,
                MySqlContainerSupport.username,
                MySqlContainerSupport.password
            )
        )
    }

    private fun recreateProbeTable(jdbc: JdbcTemplate) {
        jdbc.execute("DROP TABLE IF EXISTS service_time_zone_probe")
        jdbc.execute("CREATE TABLE service_time_zone_probe (id BIGINT PRIMARY KEY, valid_from DATETIME(6) NOT NULL)")
    }

    private fun write(jdbc: JdbcTemplate, value: LocalDateTime) {
        jdbc.update("INSERT INTO service_time_zone_probe (id, valid_from) VALUES (1, ?)") { ps ->
            ps.setTimestamp(1, Timestamp.valueOf(value))
        }
    }

    private fun read(jdbc: JdbcTemplate): LocalDateTime =
        jdbc.queryForObject("SELECT valid_from FROM service_time_zone_probe WHERE id = 1") { rs, _ ->
            rs.getTimestamp(1).toLocalDateTime()
        }!!

    private fun stored(jdbc: JdbcTemplate): String =
        jdbc.queryForObject("SELECT CAST(valid_from AS CHAR) FROM service_time_zone_probe WHERE id = 1", String::class.java)!!

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 한국_시각_0시로_받은_쿠폰_시작_시각은_DB에도_0시로_저장된다(profile: String) {
        startServiceInUtcContainer()
        val jdbc = profileJdbc(profile)
        recreateProbeTable(jdbc)

        write(jdbc, LocalDateTime.of(2026, 12, 6, 0, 0))

        assertThat(stored(jdbc)).isEqualTo("2026-12-06 00:00:00.000000")
        assertThat(read(jdbc)).isEqualTo(LocalDateTime.of(2026, 12, 6, 0, 0))
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 시간대를_맞추기_전_UTC_JVM이_쓴_시각은_맞춘_뒤에도_같은_순간으로_읽힌다(profile: String) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        recreateProbeTable(profileJdbc(profile))
        val writtenByUtcJvm = LocalDateTime.of(2026, 12, 5, 15, 30, 15, 123_456_000)
        write(profileJdbc(profile), writtenByUtcJvm)
        val storedBefore = stored(profileJdbc(profile))

        ServiceTimeZone.apply()

        assertThat(read(profileJdbc(profile)))
            .isEqualTo(writtenByUtcJvm.atOffset(ZoneOffset.UTC).atZoneSameInstant(KST).toLocalDateTime())
        assertThat(stored(profileJdbc(profile))).isEqualTo(storedBefore)
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 앱의_지금과_DB_세션의_NOW는_같은_벽시계다(profile: String) {
        startServiceInUtcContainer()

        val dbNow = profileJdbc(profile).queryForObject("SELECT CAST(NOW(6) AS CHAR)", String::class.java)!!

        assertThat(Duration.between(LocalDateTime.parse(dbNow.replace(' ', 'T')), LocalDateTime.now()).abs())
            .isLessThan(Duration.ofMinutes(5))
    }

    @ParameterizedTest
    @ValueSource(strings = ["docker", "k8s"])
    fun 시간대를_맞추기_전_UTC_JVM이_쓴_날짜는_맞춘_뒤에도_같은_날짜로_읽힌다(profile: String) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        val jdbc = profileJdbc(profile)
        jdbc.execute("DROP TABLE IF EXISTS service_time_zone_date_probe")
        jdbc.execute("CREATE TABLE service_time_zone_date_probe (id BIGINT PRIMARY KEY, period_start DATE NOT NULL)")
        profileJdbc(profile).update("INSERT INTO service_time_zone_date_probe (id, period_start) VALUES (1, ?)") { ps ->
            ps.setDate(1, Date.valueOf(LocalDate.of(2026, 12, 6)))
        }

        ServiceTimeZone.apply()

        val read = profileJdbc(profile).queryForObject("SELECT period_start FROM service_time_zone_date_probe WHERE id = 1") { rs, _ ->
            rs.getDate(1).toLocalDate()
        }
        assertThat(read).isEqualTo(LocalDate.of(2026, 12, 6))
    }

    companion object {
        private const val DATABASE = "service_time_zone_db"
        private val KST: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
