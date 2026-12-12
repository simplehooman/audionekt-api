package com.audionekt.core.notifications

import com.audionekt.core.EventSchemas
import com.audionekt.core.EventsConfig
import com.audionekt.core.IntegrationTest
import com.audionekt.core.notifications.EventsOutboxIntegrationTest.Companion.await
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import com.audionekt.core.notifications.internal.NotificationEvents
import com.audionekt.core.notifications.internal.Notifier
import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.amqp.core.AmqpAdmin
import org.springframework.amqp.core.Binding
import org.springframework.amqp.core.Queue
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.rabbitmq.autoconfigure.RabbitConnectionDetails
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.testcontainers.rabbitmq.RabbitMQContainer
import org.testcontainers.toxiproxy.ToxiproxyContainer
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The app reaches RabbitMQ through Toxiproxy here, so a test can take the broker away and back. */
@TestPropertySource(properties = ["audionekt.events.resubmit-interval=PT1S"])
@Import(EventsBrokerDownIntegrationTest.BrokerProxy::class)
class EventsBrokerDownIntegrationTest : IntegrationTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class BrokerProxy {
        @Bean
        fun toxiproxy(): ToxiproxyContainer = ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.12.0")

        @Bean
        fun rabbitProxy(
            toxiproxy: ToxiproxyContainer,
            rabbitmq: RabbitMQContainer,
        ): Proxy {
            rabbitmq.start()
            toxiproxy.start()
            val broker =
                rabbitmq.containerInfo.networkSettings.networks.values
                    .first()
                    .ipAddress
            return ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort).createProxy("rabbitmq", "0.0.0.0:$PROXY_PORT", "$broker:5672")
        }

        @Bean
        @Primary
        fun proxiedRabbit(
            toxiproxy: ToxiproxyContainer,
            rabbitmq: RabbitMQContainer,
            rabbitProxy: Proxy,
        ): RabbitConnectionDetails =
            object : RabbitConnectionDetails {
                override fun getUsername(): String = rabbitmq.adminUsername

                override fun getPassword(): String = rabbitmq.adminPassword

                override fun getAddresses(): List<RabbitConnectionDetails.Address> =
                    listOf(RabbitConnectionDetails.Address(toxiproxy.host, toxiproxy.getMappedPort(PROXY_PORT)))
            }

        companion object {
            /** First of the ports Toxiproxy's container exposes for proxies. */
            const val PROXY_PORT = 8666
        }
    }

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var notifier: Notifier

    @Autowired
    lateinit var rabbit: RabbitTemplate

    @Autowired
    lateinit var admin: AmqpAdmin

    @Autowired
    lateinit var rabbitProxy: Proxy

    private val queue = "events-broker-down-test-${UUID.randomUUID()}"

    @BeforeEach
    fun setUp() {
        jdbc.sql("DELETE FROM users").update()
        // Durable, so it outlives the connection Toxiproxy cuts.
        admin.declareQueue(Queue(queue, true, false, false))
        admin.declareBinding(
            Binding(queue, Binding.DestinationType.QUEUE, EventsConfig.EXCHANGE, NotificationEvents.NOTIFICATION_CREATED, null),
        )
    }

    @AfterEach
    fun tearDown() {
        rabbitProxy.enable()
        admin.deleteQueue(queue)
    }

    private fun user(handle: String): UUID =
        jdbc
            .sql("INSERT INTO users (handle, display_name) VALUES (:handle, :handle) RETURNING id")
            .param("handle", handle)
            .query(UUID::class.java)
            .single()

    private fun completions(userId: UUID): List<OffsetDateTime?> =
        jdbc
            .sql("SELECT completion_date FROM event_publication WHERE serialized_event LIKE :user")
            .param("user", "%$userId%")
            .query { rs, _ -> rs.getObject("completion_date", OffsetDateTime::class.java) }
            .list()

    @Test
    fun `an event written while the broker is down is delivered once it is back`() {
        val ann = user("ann")
        val bob = user("bob")

        rabbitProxy.disable()
        val notification =
            assertNotNull(notifier.notify(bob, NotificationKind.FRIEND_REQUESTED, NotificationSummary(actorId = ann, actorHandle = "ann")))
        await { completions(bob).size == 1 }
        // Several resubmissions fail while the broker is unreachable.
        Thread.sleep(3_000)
        assertEquals(listOf(null), completions(bob))

        rabbitProxy.enable()
        val message = assertNotNull(rabbit.receive(queue, 20_000), "not delivered after the broker came back")
        val body = String(message.body)
        assertEquals(emptyList(), EventSchemas.errors("notification.created", 1, body), body)
        assertEquals(notification.id.toString(), JsonMapper().readTree(body)["data"]["notification_id"].asString())
        await { completions(bob).single() != null }
        assertNull(rabbit.receive(queue, 2_000), "delivered more than once")
    }
}
