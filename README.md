# Backend

Spring Boot, PostgreSQL et Redis. Tout se lance depuis ce dossier.

```bash
cp .env.example .env
docker compose up -d
set -a && source .env && set +a
./mvnw spring-boot:run
```

Les tests : `./mvnw test`.

La documentation de l'API est sur http://localhost:8080/scalar pendant que le serveur tourne.

La lecture des pièces utilise le service Flask de Herdys. Configurer son URL complète, le jeton partagé et le fournisseur selon [la configuration du déploiement](DEPLOYMENT.md#déploiement-automatique). Les clés fournisseurs résident dans Flask ; le frontend ne les reçoit pas.

## Imports FACNO

La page `/imports` propose le lancement par période, le suivi des compteurs et la relance d’une période déjà exécutée. Les traitements se font en arrière-plan ; un seul import peut être actif, y compris entre le cron et les lancements manuels. Les auditeurs ne peuvent pas lancer ni consulter le suivi des imports.

La planification est active par défaut à 00 h, 03 h, 06 h, 09 h, 12 h, 15 h, 18 h et 21 h, fuseau `Africa/Kinshasa`. Le backend doit rester en cours d’exécution. Elle reprend la dernière période terminée avec un jour de recouvrement ; sans historique compatible, elle récupère les trois derniers jours. Utiliser le formulaire pour une reprise historique plus ancienne.

Variables facultatives : `REPORTS_SCHEDULE_ENABLED=false` désactive le cron ; `REPORTS_IMPORT_CRON="0 0 */3 * * *"` définit son expression ; `REPORTS_IMPORT_ON_STARTUP=false` désactive le lancement au démarrage. La clé `FACNO_API_KEY` est nécessaire à la récupération.

Les traitements sans activité depuis dix minutes sont marqués interrompus par le contrôle exécuté chaque minute, puis peuvent être relancés. Les anciens imports, enregistrés avant la migration V7 sans période, restent consultables ; leur période doit être saisie dans le formulaire pour les rejouer.

Les appels FACNO (liste, détail et images) utilisent Resilience4j CircuitBreaker : fenêtre de 10 appels, au moins 5 appels, seuil d’échecs de 50 %, suspension de 60 secondes puis un appel de contrôle. Une ouverture apparaît comme un échec explicite dans le suivi ; la période peut être relancée après la suspension. Les contraintes uniques sur les identifiants source des signalements et sur les photos protègent les réimports contre les doublons.

## Circuit interne et recette

La [validation des factures et les récompenses configurables](VALIDATION.md) décrit le circuit actuel, la vérification fiscale manuelle en attendant DGI-REP et la reprise des anciennes décisions.

### Activité de la file commune

Dans **Signalements → Mon activité**, chaque utilisateur habilité à traiter les dossiers (`report.review`) consulte ses propres chiffres et son historique via `GET /api/review-queue/me/activity` et `GET /api/review-queue/me/history`. Le serveur détermine l’agent à partir de la session.

Les administrateurs et superviseurs (`report.monitor`) disposent de la vue **Activité des agents** via `GET /api/review-queue/activity` et `GET /api/review-queue/history`. La synthèse inclut les agents activés sans traitement et les autres comptes ayant travaillé sur la période. Pour chaque agent, elle indique le nombre de dossiers en cours et le dernier ouvert. L’historique global accepte un filtre `agentId` (UUID).

Les quatre routes acceptent `period=TODAY|WEEK|MONTH|ALL`. La page affiche la journée par défaut, l’API conserve `ALL` en l’absence de paramètre. Les périodes commencent à minuit à Kinshasa, le lundi pour la semaine. L’historique accepte `page` à partir de zéro et `activeOnly=true` pour isoler les réservations encore valides.

Depuis l’ouverture de la file commune, chaque validation ou rejet compte à sa date de fin, y compris après renvoi. Seuls ces traitements entrent dans le calcul du temps moyen. Les libérations, expirations et nouvelles analyses restent séparées. Un dossier en cours correspond à une réservation valide, sans présumer de la présence de l’agent devant son écran.

### Contrôle et récompenses

Le contrôle des bénéficiaires, les courriers par service, le budget et les archives de rapports sont décrits dans [la recette du 10 novembre 2026](RECETTE_2026-11-10.md). Elle fournit les commandes reproductibles et les limites de validation externe. Les nouvelles API SITAX, les notifications et la gateway ne sont pas activées par ces corrections.

Dans Récompenses, les factures validées sont payables directement à partir de l’identifiant du déclarant et du numéro enregistrés dans les dossiers. Le plafond cumule les montants réservés et payés du déclarant et, le cas échéant, des autres comptes déjà rattachés au même bénéficiaire. Le rattachement manuel reste requis pour les lots du régime exceptionnel et l’ancien circuit d’approbation des primes.

## SMS Unikron

Configurer `UNIKRON_ENDPOINT`, `UNIKRON_USER_NAME` et `UNIKRON_APP_KEY` dans `.env`. `UNIKRON_SENDER_ID` vaut `FACNO RDC` par défaut. Le mode par défaut `UNIKRON_MODE=development` bloque tous les destinataires sauf `0827243119` et `0852214059`, convertis respectivement en `243827243119` et `243852214059`.

Les messages sont envoyés explicitement depuis `/messages`, par un superviseur ou administrateur. Les agents peuvent aussi préparer et envoyer une demande de nouvelle photo depuis le dossier, uniquement au déclarant enregistré. Le SMS de test est réservé aux administrateurs. Aucun brouillon existant n’est envoyé automatiquement. Les secrets, le contenu des SMS et les réponses brutes du fournisseur ne sont pas journalisés.

Le client réutilise sa connexion HTTP, avec un délai de connexion de 3 secondes, une requête limitée à 10 secondes et quatre appels simultanés maximum. Le circuit breaker utilise 10 appels, un minimum de 5 appels, un seuil de 50 % d’échecs, une ouverture de 60 secondes et une seule sonde de reprise. Les erreurs réseau, HTTP 429 et HTTP 5xx alimentent le circuit ; les erreurs locales et les autres refus HTTP ne le déclenchent pas. Aucune relance automatique n’est effectuée.

Un message transmis ou de résultat incertain ne peut pas être renvoyé par un double clic. Après une interruption, un envoi sans résultat reste à confirmer. La migration V45 conserve les brouillons et ajoute uniquement leur état courant d’envoi. Le statut « Transmis » correspond à l’acceptation par le fournisseur. La réception sur le téléphone doit être confirmée séparément.

Pour Unikron v2, configurer `UNIKRON_ENDPOINT=https://unikron.tech/api/v2/sms/send` et `UNIKRON_APP_KEY`. Le client transmet la clé dans l’en-tête Bearer et accepte l’envoi lorsque le résultat indique `SUBMITTED` avec un identifiant SMS pour le numéro demandé. La configuration v0.2 utilise `UNIKRON_USER_NAME` et envoie les champs `username`, `app_key`, `tel`, `message` et `from`. L’application accepte jusqu’à 160 caractères pour les SMS de paiement, 100 pour les autres messages et 11 pour l’expéditeur. [Contrat v2](https://unikron.tech/doc-v2) · [Contrat v0.2](https://unikron.tech/doc/v0.2)

Exécuter `./mvnw clean verify`, puis `python scripts/recette_sms.py --api-version v2 --runtime <configuration privée de recette>` pour tester le parcours avec un simulateur local. Le test réel `UnikronLiveTest` effectue un seul envoi si `UNIKRON_LIVE_TEST` désigne l’un des deux numéros autorisés et les variables Unikron sont présentes dans l’environnement du processus. Réserver son activation à une recette manuelle.

## Paiements Araka

Le versement B2C utilise `POST /v1/vas/mobilemoney/createtransfer` avec un jeton obtenu par `POST /v1/auth/token`. Configurer `ARAKA_PUBLIC_KEY` et `ARAKA_SECRET_KEY` dans les secrets d’environnement. L’URL UAT est `https://secureapi-uat.arakapay.com`. Le Compose de déploiement sélectionne `ARAKAPAY_MODE=sandbox` et `ARAKAPAY_LIVE_ENABLED=false`. [Contrat Merchant API v1](https://secureapi-uat.arakapay.com/openapi/v1.json)

La sandbox accepte les numéros de recette `+243810000001` à `004` (MPESA), `+243840000001` à `004` (ORANGE), `+243970000001` à `004` (AIRTEL) et `+243900000001` à `004` (AFRIMONEY). Le numéro doit correspondre à l’opérateur choisi. Le backend transmet le portefeuille en chiffres seuls au format `243…` et la clé `Idempotency-Key` reprend l’identifiant du versement. Le suivi utilise la référence externe et vérifie l’identifiant Araka lorsqu’il est connu.

- `GET /api/payment-transfers?statementId=UUID` : état du service et versements de l’état ; sans filtre, les 30 derniers versements. Réservé aux rôles financiers et de contrôle.
- `POST /api/payment-transfers/tests` : administrateur seulement, corps `{ "requestId": "UUID", "phone": "+243810000001", "operator": "mpesa" }`. Montant de recette fixé côté serveur à 5 000 CDF.
- `POST /api/payment-statements/{id}/transfers` : payeur seulement, corps `{ "requestId": "UUID", "lineId": "UUID", "operator": "mpesa" }`. État autorisé, bénéficiaire et récompense contrôlés ; montant et numéro repris de la ligne, jamais du navigateur.
- `POST /api/payment-transfers/{id}/checks` : payeur ou administrateur. Effectue uniquement une recherche de statut ; aucun nouvel envoi.
- L’ancien endpoint `/attempts` répond 410. Les références `SIM-*` ne sont plus présentées ni utilisées comme preuve de paiement réel. Les enregistrements source restent intacts.

V54 ajoute une file d’envoi dans PostgreSQL. L’action du payeur enregistre l’ordre et renvoie l’état « En file d’envoi ». Le traitement planifié vérifie de nouveau l’ordre autorisé, puis prend l’ordre dans une transaction avant l’appel à Araka. Après un redémarrage, les ordres encore en file sont éligibles à l’envoi et les ordres déjà pris passent par le suivi de la référence d’origine. Un délai dépassé ou une erreur 5xx laisse le versement à confirmer. Les incidents détectés avant le POST, comme un circuit ouvert, remettent le même ordre en file avec un délai.

Le rapprochement reprend par référence après une interruption. Les consultations sont espacées progressivement et limitées à 48 recherches automatiques par transaction. La vérification manuelle reste disponible ensuite. Un succès reconnu en production exige une référence d’origine concordante, un identifiant Araka encore libre et une preuve concordante du montant, de la devise et du portefeuille. Les retours incomplets ou incohérents gardent le versement à confirmer. La recette de production doit vérifier auprès d’Araka que la consultation B2C renvoie les champs nécessaires.

La route publique `/notification` transmet les notifications Araka signées au backend. Le rapprochement applique la même vérification pour les notifications et le suivi par référence. Le journal indique le solde, les montants par opérateur, les ordres en attente depuis plus de 30 minutes et les SMS à vérifier.

En production, l’autorisation d’un état classique conserve son avis de mise en paiement. Chaque versement confirmé déclenche un seul reçu en UTF-8 indiquant le montant réellement versé et le nombre de signalements payés lors de ce versement. Les tentatives en attente, refusées ou sans preuve valide ne déclenchent aucun reçu.

Les agents habilités à lire et à examiner les signalements retrouvent les renvois de Récompenses dans **Paiements → Factures renvoyées**. La route `GET /api/reports/payment-returns?page=0` liste uniquement les renvois qui attendent une décision. La revalidation rétablit la prime initiale et le rejet maintient son exclusion.

Les résultats sandbox restent dans `payment_transfer` et ne soldent aucune récompense, n’alimentent aucun indicateur de paiement réel et ne déclenchent aucun SMS. En production, un résultat confirmé inscrit une seule preuve dans le registre des paiements. Les corrections et changements du numéro bénéficiaire sont bloqués pendant un versement de production en cours ou incertain.

Après `./mvnw clean verify`, lancer `scripts/recette_araka.py --runtime /chemin/prive/runtime.json` avec les conteneurs PostgreSQL et Redis isolés de la recette de validation. Le fournisseur est simulé localement. `PaymentTransfersMigrationTest` utilise `VALIDATION_JDBC_URL`, `VALIDATION_DB_USER`, `VALIDATION_DB_PASSWORD` et une base éphémère distincte. Avec `ARAKAPAY_LIVE_TEST=sandbox-v1` et les clés UAT, `./mvnw -Dtest=ArakaLiveTest test` envoie 5 000 CDF au seul numéro Orange Money de recette et vérifie son statut final.
