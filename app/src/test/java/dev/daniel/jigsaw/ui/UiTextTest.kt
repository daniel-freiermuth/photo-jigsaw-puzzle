package dev.daniel.jigsaw.ui

import dev.daniel.jigsaw.R
import dev.daniel.jigsaw.source.FolderUnavailableException
import dev.daniel.jigsaw.source.HttpStatusException
import dev.daniel.jigsaw.source.UnsupportedServerException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.FileNotFoundException
import java.io.IOException

class UiTextTest {
    @Test
    fun `password problems and missing shares get their own explanation, other statuses show the code`() {
        assertEquals(UiText(R.string.error_access_denied), HttpStatusException(401, "u").toUiText())
        assertEquals(UiText(R.string.error_access_denied), HttpStatusException(403, "u").toUiText())
        assertEquals(UiText(R.string.error_not_found), HttpStatusException(404, "u").toUiText())
        assertEquals(UiText(R.string.error_http, listOf(502)), HttpStatusException(502, "u").toUiText())
    }

    @Test
    fun `a server too old for shared albums is not reported as a problem with the link`() {
        assertEquals(
            UiText(R.string.error_unsupported_server),
            UnsupportedServerException(HttpStatusException(403, "u")).toUiText(),
        )
    }

    @Test
    fun `an unreadable folder and a vanished file get their own explanation`() {
        assertEquals(
            UiText(R.string.error_folder_unavailable),
            FolderUnavailableException(SecurityException("Permission Denial")).toUiText(),
        )
        assertEquals(UiText(R.string.error_file_missing), FileNotFoundException("content://t/a.jpg").toUiText())
    }

    @Test
    fun `unrecognised failures still tell the user what happened`() {
        assertEquals(UiText(R.string.error_other, listOf("disk full")), IOException("disk full").toUiText())
        assertEquals(UiText(R.string.error_other, listOf("IOException")), IOException().toUiText())
    }
}
