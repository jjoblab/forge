package jo.forge.api;

/**
 * Un diagnostic vu par l'éditeur (protocole 15, notifications
 * {@code WORKSPACE_DIAGNOSTICS} et réponse {@code WORKSPACE_KOTLIN_ANALYSIS}).
 *
 * <p>La réplique du diagnostic interne du moteur : sévérité, fichier, ligne,
 * colonne, code, message, outil. Le pont le traduit en diagnostic LSP sans
 * rien interpréter.</p>
 *
 * @param severity la sévérité : {@code ERROR}, {@code WARNING}, {@code INFO}.
 * @param file     le fichier (chemin absolu).
 * @param line     la ligne (1-based ; 0 si sans ligne).
 * @param column   la colonne (1-based ; 0 si sans colonne).
 * @param code     le code du diagnostic (ex. identifiant kotlinc) ; vide si
 *                 aucun.
 * @param message  le message humain.
 * @param tool     l'outil émetteur (ex. {@code kotlinc}, {@code aapt2}).
 */
public record WorkspaceDiagnostic(String severity, String file, int line,
                                  int column, String code, String message,
                                  String tool) {

    public WorkspaceDiagnostic {
        if (severity == null || severity.isBlank()) {
            severity = "ERROR";
        }
        if (file == null) {
            file = "";
        }
        code = code == null ? "" : code;
        if (message == null) {
            message = "";
        }
        tool = tool == null ? "" : tool;
    }
}
