package jo.forge.ksppart.compat;

/**
 * Shim de {@code javax.swing.JOptionPane} pour ART : les boîtes de dialogue
 * d'erreur du chargeur de plugins ({@code PluginManagerCore}) — sans tête,
 * elles ne s'affichent pas, le message part au journal (comme la plateforme
 * IntelliJ headless le fait déjà).
 */
public class JOptionPane extends JComponent {
}
