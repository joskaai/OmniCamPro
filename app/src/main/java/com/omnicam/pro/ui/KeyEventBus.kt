package com.omnicam.pro.ui

/**
 * Puente entre los eventos de tecla de volumen (Activity) y la lógica de la
 * UI Compose. El `handler` devuelve true si consumió el evento.
 */
object KeyEventBus {
    @Volatile
    var handler: ((keyCode: Int) -> Boolean)? = null
}
