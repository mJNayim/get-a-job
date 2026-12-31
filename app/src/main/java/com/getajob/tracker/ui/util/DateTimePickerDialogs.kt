package com.getajob.tracker.ui.util

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateTimePickerFlow(
    initialEpochMillis: Long,
    titleDate: String,
    titleTime: String,
    onDismiss: () -> Unit,
    onDateTimeSelected: (Long) -> Unit
) {
    val zone = ZoneId.systemDefault()
    val initialZoned = Instant.ofEpochMilli(initialEpochMillis).atZone(zone)
    var showTimeStep by remember { mutableStateOf(false) }
    var selectedUtcDateMillis by remember {
        mutableLongStateOf(
            initialZoned.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
    }

    if (!showTimeStep) {
        val dateState = rememberDatePickerState(initialSelectedDateMillis = selectedUtcDateMillis)
        DatePickerDialog(
            onDismissRequest = onDismiss,
            confirmButton = {
                TextButton(
                    onClick = {
                        dateState.selectedDateMillis?.let { selectedUtcDateMillis = it }
                        showTimeStep = true
                    }
                ) { Text("Next") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        ) {
            DatePicker(state = dateState, title = { Text(titleDate) })
        }
    } else {
        val timeState = rememberTimePickerState(
            initialHour = initialZoned.hour,
            initialMinute = initialZoned.minute,
            is24Hour = false
        )
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(titleTime) },
            text = { TimePicker(state = timeState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val date: LocalDate = Instant.ofEpochMilli(selectedUtcDateMillis)
                            .atZone(ZoneOffset.UTC)
                            .toLocalDate()
                        val time = LocalTime.of(timeState.hour, timeState.minute)
                        val resultEpoch = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
                        onDateTimeSelected(resultEpoch)
                    }
                ) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        )
    }
}
