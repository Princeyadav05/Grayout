package com.princeyadav.grayout.logic

/**
 * The Settings About line: one short line in plain words. It starts with the same grayscale state Home
 * shows, so the two screens never disagree, then says whether Grayout runs in the background. The
 * background service is needed only for automatic restore, kept-in-color apps or a running color break
 * ([com.princeyadav.grayout.service.shouldServiceRun]), so "not running" is normal without all three
 * and must not read as grayscale being off. Schedules run on system alarms (AlarmManager), not on the
 * service, so with a schedule enabled the idle line says that instead of "nothing runs". Until the
 * schedules are loaded ([isAnyScheduleEnabled] is null) an idle line stops after the grayscale state.
 */
internal fun aboutStatusLine(
    isGrayscaleOn: Boolean,
    isServiceRunning: Boolean,
    isServiceExpected: Boolean,
    isAnyScheduleEnabled: Boolean?,
): String {
    val grayscale = if (isGrayscaleOn) "Grayscale is on." else "Grayscale is off."
    val service = when {
        isServiceRunning -> "Running in the background."
        isServiceExpected -> "Background work stopped unexpectedly."
        isAnyScheduleEnabled == null -> return grayscale
        isAnyScheduleEnabled -> "Schedules run on system alarms."
        else -> "Nothing runs in the background."
    }
    return "$grayscale $service"
}
