package de.caritas.cob.userservice.api.service.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.config.LifecycleEventsConfig;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.amqp.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * ORISO-UserService#1837 against a real broker, with the service's own RabbitMQ settings: an event
 * counts as delivered only when the broker took it.
 */
@Testcontainers(disabledWithoutDocker = true)
class LifecycleEventDeliveryRabbitIT {

  private static final SessionInteraction APPOINTMENT =
      SessionInteraction.appointment(3L, 16L, 4L, "consultant-1", "appointment-1");

  @Container
  private static final GenericContainer<?> RABBIT =
      new GenericContainer<>(DockerImageName.parse("rabbitmq:3.13-alpine"))
          .withExposedPorts(5672)
          .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1))
          .withStartupTimeout(Duration.ofMinutes(2));

  private final ApplicationContextRunner service =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
          .withUserConfiguration(LifecycleEventsConfig.class, LifecycleEventPublisher.class)
          .withPropertyValues(
              "spring.rabbitmq.host=" + RABBIT.getHost(),
              "spring.rabbitmq.port=" + RABBIT.getMappedPort(5672),
              "spring.rabbitmq.username=guest",
              "spring.rabbitmq.password=guest",
              "lifecycle.events.enabled=true");

  @Test
  void aConfirmedEvent_Should_CountAsDeliveredAndReachItsQueue() {
    service.run(
        context -> {
          var admin = new RabbitAdmin(context.getBean(RabbitTemplate.class));
          admin.declareQueue(new Queue("add-on"));
          admin.declareExchange(context.getBean(TopicExchange.class));
          admin.declareBinding(
              BindingBuilder.bind(new Queue("add-on"))
                  .to(context.getBean(TopicExchange.class))
                  .with("session.interaction"));

          assertThat(publisher(context).deliverSessionInteraction("event-1", APPOINTMENT)).isTrue();

          var received = context.getBean(RabbitTemplate.class).receive("add-on", 5000);
          assertThat(received).isNotNull();
          assertThat(received.getMessageProperties().getMessageId()).isEqualTo("event-1");
        });
  }

  /** The broker refuses only after the send returned, so without confirms it looks delivered. */
  @Test
  void anEventTheBrokerRefuses_Should_NotCountAsDelivered() {
    service.run(
        context -> {
          var publisher = publisher(context);
          ReflectionTestUtils.setField(publisher, "exchangeName", "oriso.missing");

          assertThat(publisher.deliverSessionInteraction("event-2", APPOINTMENT)).isFalse();
        });
  }

  /** Without a subscribed add-on nobody is owed the event, so it must not be repeated for ever. */
  @Test
  void anEventNobodySubscribedTo_Should_CountAsDelivered() {
    service.run(
        context -> {
          var admin = new RabbitAdmin(context.getBean(RabbitTemplate.class));
          admin.declareExchange(new TopicExchange("oriso.unbound"));
          var publisher = publisher(context);
          ReflectionTestUtils.setField(publisher, "exchangeName", "oriso.unbound");

          assertThat(publisher.deliverSessionInteraction("event-4", APPOINTMENT)).isTrue();
        });
  }

  @Test
  void anUnreachableBroker_Should_NotCountAsDelivered() {
    service
        .withPropertyValues("spring.rabbitmq.host=127.0.0.1", "spring.rabbitmq.port=1")
        .run(
            context ->
                assertThat(publisher(context).deliverSessionInteraction("event-3", APPOINTMENT))
                    .isFalse());
  }

  private static LifecycleEventPublisher publisher(ApplicationContext context) {
    return context.getBean(LifecycleEventPublisher.class);
  }
}
