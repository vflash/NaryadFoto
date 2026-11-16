package ru.zavod.naryadfoto.ui

import java.text.SimpleDateFormat
import java.util.Locale

private val dateTimeFormat = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())

fun formatDateTime(timestamp: Long): String = dateTimeFormat.format(timestamp)
