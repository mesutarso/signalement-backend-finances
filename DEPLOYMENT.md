# Backend et données — Coolify

Le raccordement à l’application OCR privée est décrit dans la section [Déploiement automatique](#déploiement-automatique).

Source : `https://github.com/mesutarso/signalement-backend-finances.git`, branche `main`.

## Déploiement automatique

L’application est reliée à la GitHub App déjà installée dans Coolify. **Deploy on push (webhooks)** est activé : un push sur `main` déclenche la construction du backend et la mise à jour de la stack existante. Vérifier le SHA du commit et le résultat dans les journaux de déploiement. Les volumes PostgreSQL et Redis et les alias privés sont conservés.

Le backend et l’OCR restent privés ; seul le frontend possède un domaine public. Les variables `HERDYS_OCR_BASE_URL=http://signalements-ocr:5000/ocr`, `HERDYS_OCR_API_TOKEN`, `HERDYS_OCR_MODEL=mistral` et `HERDYS_OCR_TIMEOUT=200s` sont configurées dans Coolify. Les valeurs secrètes ne doivent pas être publiées dans Git.

## Installation et réseau

Créer une application depuis ce dépôt avec le build Docker Compose. Répertoire `/`, fichier `/docker-compose.production.yml`. La stack contient backend, PostgreSQL 18 et Redis 8. Ne configurer aucun domaine ni port public pour cette stack.

Le réseau externe `coolify` doit exister sur le serveur et être partagé avec l’application frontend. L’alias privé du backend est `signalements-backend` ; le frontend utilise `BACKEND_URL=http://signalements-backend:8080`. PostgreSQL et Redis restent sur le réseau interne `data`, inaccessible au frontend. Le backend conserve une sortie Internet pour FACNO et la lecture des pièces.

## Variables

Pour Araka Merchant API v1, configurer `ARAKA_PUBLIC_KEY`, `ARAKA_SECRET_KEY` et `ARAKAPAY_BASE_URL=https://secureapi-uat.arakapay.com` en recette. Le Compose sélectionne par défaut `ARAKAPAY_MODE=sandbox` et `ARAKAPAY_LIVE_ENABLED=false`. L’API de production est `https://api.arakapay.com`. Vérifier les ordres v0 encore en attente dans le portail Araka avant de basculer le suivi vers la v1.

Pour recevoir les notifications, activer leur signature dans le portail Araka et configurer la même valeur dans `ARAKA_WEBHOOK_SECRET` côté backend. Renseigner `ARAKA_NOTIFICATION_URL=https://signalement-facno.io/notification` sur le backend et déployer le frontend qui expose cette route. L’application vérifie la signature et conserve la notification avant de répondre `204`. Le rapprochement par référence continue pour les notifications manquantes. Le seuil d’alerte du solde est configurable avec `ARAKA_LOW_BALANCE_CDF`.

Configurer `UNIKRON_APP_KEY` et, si nécessaire, `UNIKRON_SENDER_ID` dans Coolify. Le Compose de production sélectionne Unikron v2 et le mode production. L’envoi d’un SMS se fait depuis une action du portail. Le bouton de test est réservé au mode développement.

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
