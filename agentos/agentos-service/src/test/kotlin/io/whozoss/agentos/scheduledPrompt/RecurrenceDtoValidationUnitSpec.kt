package io.whozoss.agentos.scheduledPrompt

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.api.scheduledPrompt.RecurrenceDto
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import java.time.LocalTime

/** Cross-field rule between [RecurrenceDto.unit] and [RecurrenceDto.every]. */
class RecurrenceDtoValidationUnitSpec : StringSpec({

    fun dto(unit: SchedulerUnit, every: Int?) = RecurrenceDto(unit = unit, timeUtc = LocalTime.MIDNIGHT, every = every)

    "interval units require every >= 1" {
        dto(SchedulerUnit.MINUTE, 15).isEveryValidForUnit shouldBe true
        dto(SchedulerUnit.HOUR, 1).isEveryValidForUnit shouldBe true
        dto(SchedulerUnit.MINUTE, null).isEveryValidForUnit shouldBe false
        dto(SchedulerUnit.HOUR, 0).isEveryValidForUnit shouldBe false
    }

    "calendar units accept no every, or every = 1" {
        dto(SchedulerUnit.WEEK, null).isEveryValidForUnit shouldBe true
        dto(SchedulerUnit.MONTH, 1).isEveryValidForUnit shouldBe true
        dto(SchedulerUnit.WEEK, 2).isEveryValidForUnit shouldBe false
    }

    "toDomain drops every for calendar units" {
        dto(SchedulerUnit.WEEK, 1).toDomain().every shouldBe null
        dto(SchedulerUnit.MINUTE, 15).toDomain().every shouldBe 15
    }
})
