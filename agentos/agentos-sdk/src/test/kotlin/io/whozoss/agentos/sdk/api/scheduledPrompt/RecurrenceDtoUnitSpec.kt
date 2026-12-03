package io.whozoss.agentos.sdk.api.scheduledPrompt

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import java.time.LocalTime

/**
 * Unit tests for the [RecurrenceDto] cross-field `@AssertTrue` constraint on `interval`.
 *
 * Like [PlanningDtoUnitSpec], the computed boolean is asserted directly: agentos-sdk has no Bean
 * Validation implementation on its test classpath.
 */
class RecurrenceDtoUnitSpec : StringSpec({

    fun recurrence(unit: SchedulerUnit, interval: Int) =
        RecurrenceDto(unit = unit, interval = interval, timeUtc = LocalTime.of(9, 0))

    "interval defaults to 1" {
        RecurrenceDto(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(9, 0)).interval shouldBe 1
    }

    // MINUTE: 1-59

    "MINUTE: 0 is invalid" {
        recurrence(SchedulerUnit.MINUTE, 0).isIntervalValid.shouldBeFalse()
    }

    "MINUTE: 1 and 59 are valid" {
        recurrence(SchedulerUnit.MINUTE, 1).isIntervalValid.shouldBeTrue()
        recurrence(SchedulerUnit.MINUTE, 59).isIntervalValid.shouldBeTrue()
    }

    "MINUTE: 60 is invalid" {
        recurrence(SchedulerUnit.MINUTE, 60).isIntervalValid.shouldBeFalse()
    }

    // HOUR: 1-23

    "HOUR: 1 and 23 are valid" {
        recurrence(SchedulerUnit.HOUR, 1).isIntervalValid.shouldBeTrue()
        recurrence(SchedulerUnit.HOUR, 23).isIntervalValid.shouldBeTrue()
    }

    "HOUR: 0 and 24 are invalid" {
        recurrence(SchedulerUnit.HOUR, 0).isIntervalValid.shouldBeFalse()
        recurrence(SchedulerUnit.HOUR, 24).isIntervalValid.shouldBeFalse()
    }

    // DAY: 1-31

    "DAY: 1 and 31 are valid" {
        recurrence(SchedulerUnit.DAY, 1).isIntervalValid.shouldBeTrue()
        recurrence(SchedulerUnit.DAY, 31).isIntervalValid.shouldBeTrue()
    }

    "DAY: 0 and 32 are invalid" {
        recurrence(SchedulerUnit.DAY, 0).isIntervalValid.shouldBeFalse()
        recurrence(SchedulerUnit.DAY, 32).isIntervalValid.shouldBeFalse()
    }

    // WEEK / MONTH: exactly 1

    "WEEK and MONTH: 1 is valid" {
        recurrence(SchedulerUnit.WEEK, 1).isIntervalValid.shouldBeTrue()
        recurrence(SchedulerUnit.MONTH, 1).isIntervalValid.shouldBeTrue()
    }

    "WEEK and MONTH: anything other than 1 is invalid" {
        recurrence(SchedulerUnit.WEEK, 2).isIntervalValid.shouldBeFalse()
        recurrence(SchedulerUnit.MONTH, 2).isIntervalValid.shouldBeFalse()
        recurrence(SchedulerUnit.WEEK, 0).isIntervalValid.shouldBeFalse()
    }
})
