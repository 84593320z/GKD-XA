package li.gkd.selector.property

internal actual fun String.compilePlatformRegex(): RegexCompileResult {
    val regex = try {
        Regex(this)
    } catch (error: IllegalArgumentException) {
        return RegexCompileResult.Failure(
            listOfNotNull(error::class.simpleName, error.message)
                .distinct()
                .joinToString(": "),
        )
    }
    return RegexCompileResult.Success { input ->
        input.length <= MAX_REGEX_INPUT_LENGTH && regex.matches(input)
    }
}
