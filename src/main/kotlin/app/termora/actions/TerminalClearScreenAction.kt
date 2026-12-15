package app.termora.actions

import app.termora.I18n
import app.termora.terminal.clearScreenAndHistory

class TerminalClearScreenAction : AnAction() {
    companion object {
        const val CLEAR_SCREEN = "ClearScreen"
    }

    init {
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.actions.clear-screen"))
        putValue(ACTION_COMMAND_KEY, CLEAR_SCREEN)
    }

    override fun actionPerformed(evt: AnActionEvent) {
        val terminal = evt.getData(DataProviders.Terminal) ?: return
        terminal.clearScreenAndHistory()
        evt.consume()
    }


}