package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.awt.event.InvocationEvent} pour ART : l'événement
 * d'exécution différée sur l'EDT — aucun n'est jamais produit (la file
 * rend {@code null}).
 */
public class InvocationEvent extends AWTEvent {
}
