# Backend et données — Coolify

## Déploiement automatique

Dans **SIGNALEMENT FACNO / production**, l’application **Backend Signalements - Production** suit la branche `production/serveur-2` du [dépôt backend](https://github.com/mesutarso/signalement-backend-finances). Dans **Git Source**, conserver `HEAD` comme **Commit SHA**. Dans **Advanced → Auto deploy**, sélectionner **Deploy on push (webhooks)**.

Avant de pousser sur cette branche, vérifier le journal de production et les lots en cours pour éviter d’interrompre un versement. La migration V59 élargit le champ du texte des SMS et associe chaque nouveau reçu au versement confirmé. Vérifier le commit, le résultat du déploiement et la fin des migrations dans Coolify avant de publier le frontend. Conserver les ressources PostgreSQL et Redis existantes du serveur 2.

### Vérification de la livraison V59

1. Dans **Deployment Logs**, contrôler la source du déploiement et le SHA sur la branche de production. Si le déploiement est déjà en cours, attendre sa fin.
2. Dans **Runtime Logs**, vérifier la migration Flyway vers la version 59 et le démarrage de Spring Boot. Une construction réussie ne garantit pas le démarrage du serveur.
3. Après mise en ligne du frontend, vérifier en lecture seule le bilan de production et les listes **Paiements → Récompenses** et **Paiements → Factures renvoyées**. Éviter tout virement ou SMS de test en production.

## Ancienne installation Docker Compose

Les indications ci-dessous décrivent la pile historique. Sur le serveur 2, les services sont des ressources distinctes et le frontend joint le backend via `signalements-backend-prod:8080`.

Le backend et l’OCR restent privés ; seul le frontend possède un domaine public. Les variables `HERDYS_OCR_BASE_URL=http://signalements-ocr:5000/ocr`, `HERDYS_OCR_API_TOKEN`, `HERDYS_OCR_MODEL=mistral` et `HERDYS_OCR_TIMEOUT=200s` sont configurées dans Coolify. Les valeurs secrètes ne doivent pas être publiées dans Git.

## Installation et réseau

Créer une application depuis ce dépôt avec le build Docker Compose. Répertoire `/`, fichier `/docker-compose.production.yml`. La stack contient backend, PostgreSQL 18 et Redis 8. Ne configurer aucun domaine ni port public pour cette stack.

Le réseau externe `coolify` doit exister sur le serveur et être partagé avec l’application frontend. L’alias privé du backend est `signalements-backend` ; le frontend utilise `BACKEND_URL=http://signalements-backend:8080`. PostgreSQL et Redis restent sur le réseau interne `data`, inaccessible au frontend. Le backend conserve une sortie Internet pour FACNO et la lecture des pièces.

## Variables

Pour Araka Merchant API v1, configurer `ARAKA_PUBLIC_KEY`, `ARAKA_SECRET_KEY` et `ARAKAPAY_BASE_URL=https://secureapi-uat.arakapay.com` en recette. Le Compose sélectionne par défaut `ARAKAPAY_MODE=sandbox` et `ARAKAPAY_LIVE_ENABLED=false`. L’API de production est `https://api.arakapay.com`. Vérifier les ordres v0 encore en attente dans le portail Araka avant de basculer le suivi vers la v1.

Pour recevoir les notifications, activer leur signature dans le portail Araka et configurer la même valeur dans `ARAKA_WEBHOOK_SECRET` côté backend. Renseigner `ARAKA_NOTIFICATION_URL=https://signalement-facno.io/notification` sur le backend et déployer le frontend qui expose cette route. L’application vérifie la signature et conserve la notification avant de répondre `204`. Le rapprochement par référence continue pour les notifications manquantes. Le seuil d’alerte du solde est configurable avec `ARAKA_LOW_BALANCE_CDF`.

Configurer `UNIKRON_APP_KEY` et, si nécessaire, `UNIKRON_SENDER_ID` dans Coolify. Le Compose de production sélectionne Unikron v2 et le mode production. Les reçus de paiement sont envoyés automatiquement après confirmation. Le bouton de test est réservé au mode développement.

La livraison inclut les migrations V44 (validation et récompenses configurables) et V45 (état courant des envois SMS). Sauvegarder la base avant leur application. Déployer le backend puis le frontend, puis vérifier la connexion, la file agent, les dossiers à vérifier, `/recompenses`, `/regles` et `/messages`. Les anciennes routes `/points` et `/primes` sont supprimées.

Saisir les valeurs du fichier `.env.production.example` dans Coolify. Coolify génère les mots de passe PostgreSQL et Redis à partir des variables SERVICE_PASSWORD_64_POSTGRES et SERVICE_PASSWORD_64_REDIS. Saisir séparément le mot de passe administrateur initial. Ne pas publier `.env` ou `.env.production`. `APP_FRONTEND_ORIGIN` doit être le domaine HTTPS réel du frontend, sans port interne ni barre finale.

## Persistance

- `postgres-data:/var/lib/postgresql` : données métier, comptes, pièces jointes et lectures.
- `redis-data:/data` : sessions, avec journal AOF.

Les volumes sont conservés lors du remplacement des conteneurs. Ne pas supprimer les volumes ou la ressource pour mettre à jour le code. Le script `scripts/backup-postgres.sh` effectue une sauvegarde PostgreSQL au format pg_dump. Le lancer sur le serveur avec le nom du projet Compose Coolify et son fichier Compose réels. Configurer son exécution quotidienne, une copie hors serveur et tester la restauration dans une base distincte. La première installation crée une base vide ; elle ne transfère pas les données de développement.

Le backend démarre après les contrôles de santé des bases et applique Flyway. Aucun import FACNO n’est déclenché au démarrage ; le cron prend ensuite le relais.

Publier `Dockerfile`, `.dockerignore` et `docker-compose.production.yml` avant de lancer le déploiement. Déployer le backend avant le frontend. Les Dockerfiles sont construits avec Java 25 et Next.js standalone.

## État du déploiement

La version applicative et les fichiers de déploiement sont publiés sur `main` dans les deux dépôts. Les mots de passe PostgreSQL et Redis seront générés par Coolify. Le mot de passe administrateur initial est une variable de production privée, jamais une valeur dans Git.

Déploiement vérifié le 7 novembre 2026 dans `TOMBOLA / production` : backend `kosvtovbg3uqgnpjzhetk6mn`, frontend `yl0jdaj9bukjf7frcc00htkg`. Les deux applications sont saines. Le frontend est disponible sur `https://signalements.72.62.16.125.sslip.io` avec un certificat valide. La connexion administrateur et les pages Signalements, Indicateurs, Imports et Comptes ont été vérifiées en HTTPS.

Le backend utilise le mode Docker Compose géré par Coolify, fichier `/docker-compose.production.yml`, sans domaine ni port public. Ne pas activer la connexion automatique de tous les services au réseau prédéfini : seul le backend rejoint explicitement `coolify`. Les alias `signalements-postgres` et `signalements-redis` évitent les conflits DNS avec les autres applications du serveur. Les volumes existants sont `kosvtovbg3uqgnpjzhetk6mn_postgres-data` et `kosvtovbg3uqgnpjzhetk6mn_redis-data`. Les 36 migrations sont validées au démarrage. La tâche temporaire de diagnostic a été supprimée.

FACNO est configuré et le planning d’import est activé. Les paramètres optionnels Mistral et Herdys ne sont pas renseignés ; aucune valeur n’était fournie localement. Les sauvegardes automatiques hors serveur restent à configurer.

Validation locale : images frontend/backend construites ; quatre services sains dans une stack isolée ; communication frontend → backend par DNS Docker ; données PostgreSQL/Redis conservées après remplacement des conteneurs ; script de sauvegarde PostgreSQL vérifié. La stack de test est supprimée. Les 121 tests backend passent.

## Livraison du 19 novembre 2026 — complétion des factures

La migration additive V49 rattache chaque SMS de nouvelle photo à sa demande. Déployer le backend avant le frontend, après sauvegarde PostgreSQL. Le nouveau moteur reclasse les pièces illisibles ou sans NIF parmi les dossiers à compléter, en réutilisant les lectures disponibles. Les protections des paiements en cours et des dossiers historiques sont conservées. Le frontend précédent doit être remplacé avec cette livraison : la confirmation TVA requiert désormais une référence de contrôle.

## Sécurité des paiements et des pièces

Les migrations V56 et V57 ajoutent les plafonds, l’état du contrôle Araka et le suivi des sélections. Déployer le serveur applicatif avant l’interface, après vérification des lots en cours. Les versions antérieures du serveur ne contrôlent pas les plafonds. Éviter que deux versions traitent des ordres simultanément pendant la bascule.

### Plafonds de production

Dans **Paiements → Journal → Modifier les plafonds**, un administrateur peut régler séparément les deux montants. Valeurs initiales de 5 000 000 CDF par jour et de 5 000 000 CDF par lot. Saisir des entiers positifs. Le plafond du lot ne peut pas excéder celui du jour. Le journal conserve l’auteur et les valeurs avant et après modification.

Le calcul regroupe tous les opérateurs, de minuit à minuit à Kinshasa. Il inclut les ordres du jour envoyés, en attente ou incertains et les ordres encore en file, même réservés la veille. Un refus définitif libère le montant. Une baisse de plafond n’annule aucun engagement existant. Le serveur refuse intégralement toute nouvelle sélection qui dépasse le disponible. Les essais en environnement sandbox sont exclus.

### Réception des confirmations

En production active, une requête signée sans ordre financier vérifie le trajet public vers le webhook environ chaque minute. Après trois échecs consécutifs, une alerte apparaît pour les utilisateurs autorisés à consulter les paiements. Le premier contrôle réussi clôt l’incident. Les deux transitions figurent dans le journal. Un contrôle absent depuis quatre minutes et les ordres non résolus sans notification depuis quinze minutes sont signalés séparément.

Une sonde réussie confirme l’accessibilité du point de réception. Elle ne démontre pas qu’Araka émet ses propres notifications. En cas d’incident, consulter les opérations en attente et vérifier leur statut avant toute relance. Aucune alerte externe n’est envoyée. Si la plateforme entière est arrêtée, consulter le journal à la reprise.

### Renouvellement des accès

1. Inventorier les titulaires des jetons Coolify, des comptes du serveur retiré, de l’OCR, de FACNO, d’Unikron et d’Araka. Vérifier les droits et les derniers usages auprès du propriétaire de chaque service.
2. Préparer les clés de remplacement dans le gestionnaire de secrets. Les injecter uniquement à l’exécution. Procéder service par service, vérifier la lecture ou le statut avec le nouvel accès puis révoquer l’ancien chez le fournisseur. Consigner la date et le responsable, sans la valeur du secret.
3. Pour une rotation planifiée du webhook, configurer la nouvelle clé dans `ARAKA_WEBHOOK_SECRET` et l’ancienne dans `ARAKA_WEBHOOK_PREVIOUS_SECRET`. Fournir une échéance ISO 8601 UTC dans `ARAKA_WEBHOOK_PREVIOUS_UNTIL`, au maximum 24 h après le démarrage. Mettre à jour Araka, vérifier la réception, puis retirer les deux variables temporaires. En cas de fuite, révoquer immédiatement la clé concernée sans période de transition.

### Contrôles d’exploitation

- Pour les comptes ayant accès aux paiements, la session expire après 30 minutes d’inactivité ou deux heures au total. Les sondes de suivi ne renouvellent pas le délai.
- Le journal présente les connexions et exports des 15 dernières minutes. Examiner à partir de cinq refus de connexion ou dix exports. Ces indicateurs ne suspendent pas les utilisateurs.
- Les imports acceptent JPEG, PNG, WebP, HEIC et HEIF dans la limite de 5 Mio et de 50 millions de pixels par photo. Les fichiers refusés restent à récupérer. Faire valider la durée de conservation, les destinataires des exports et les conditions du prestataire OCR avant toute purge.
- Contrôler les propositions hebdomadaires de Dependabot et les constructions des images avant publication. Aucune fusion automatique.

## Photos FACNO et récupération individuelle (V61)

Le backend décode localement l’image principale HEIC ou HEIF. Le JPEG sans métadonnées sert à l’affichage, à la lecture OCR et aux exports. La table privée `app.report_photo_original` conserve les octets d’origine avec le même identifiant de photo. La détection des doublons utilise l’empreinte de l’original. La migration ajoute cette table et la colonne nullable `app.report.photo_recovery_issue` sans réécrire les dossiers.

Dans **Signalements → Facture**, choisir **Traiter et récupérer les photos** sur un dossier disponible ou **Réessayer la récupération des photos** dans son propre traitement. Les dossiers clôturés exigent le droit d’import et gardent leur décision. Aucun SMS n’est envoyé par cette action. Une ancienne pièce HEIF déjà en base est convertie sur place en gardant son identifiant. Une photo absente de FACNO reste récupérable si elle est fournie plus tard.

Le Dockerfile vérifie le décodage d’une mire HEIC synthétique à la construction. Hors Docker, utiliser Python 3.12 dans un environnement virtuel activé, installer `python3 -m pip install --only-binary=:all: -r src/main/python/requirements.txt`, puis exécuter `./mvnw clean verify -Dheif.test=true`. Les variables de recette PostgreSQL sont documentées dans VALIDATION.md.
