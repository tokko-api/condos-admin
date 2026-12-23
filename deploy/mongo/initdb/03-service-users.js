// S5-04 (ARQ-26): un usuario de Mongo POR MICROSERVICIO, cada uno con un rol propio limitado a SUS colecciones
// de la base `condos` (mínimo privilegio). Nadie recibe dropCollection ni dropDatabase.
//  - Las auditorías (auth: account_audit, board: payment_info_audit) son de SOLO inserción: find + insert, sin
//    update ni remove (la auditoría de CLABE no se puede borrar desde la app).
//  - S11-06: el saldo inicial por condominio (board: board_opening_balances) es de find + insert + update, SIN remove
//    (se corrige, nunca se borra); su bitácora board_opening_balance_audit es de solo inserción.
//  - Idempotente: crea o actualiza roles y usuarios (la contraseña se sincroniza con el .env, sirve para rotarla).
//
// Dos formas de ejecutarse:
//  1. initdb (volumen NUEVO): docker-entrypoint.sh lo corre ya autenticado como root.
//  2. Volumen existente: deploy/mongo/migrate-users.sh lo corre con `mongosh --file` dentro del contenedor; el
//     script se autentica como root leyendo process.env (nunca en argv).
// Las credenciales llegan por el entorno del contenedor mongo (MONGO_<SERVICIO>_API_USER / _PASSWORD).
(function () {
  const DB = 'condos';
  const FULL = ['find', 'insert', 'update', 'remove', 'createIndex', 'dropIndex', 'listIndexes', 'createCollection'];
  const APPEND_ONLY = ['find', 'insert', 'listIndexes', 'createCollection'];
  const NO_REMOVE = ['find', 'insert', 'update', 'listIndexes', 'createCollection']; // S11-06
  // Colecciones por servicio (@Document / constantes COLLECTION de cada módulo). Si un servicio agrega una
  // colección, se agrega aquí: sin privilegio la operación falla con Unauthorized (código 13).
  const SERVICES = [
    { name: 'auth', env: 'AUTH', full: ['auth_account', 'password_change_attempts', 'auth_tokens', 'auth_rate_limits'], appendOnly: ['account_audit'] }, // S12-02/03: tokens y límites
    { name: 'user', env: 'USER', full: ['user_profile'], appendOnly: [] },
    { name: 'tenant', env: 'TENANT', full: ['tenants'], appendOnly: [] },
    { name: 'board', env: 'BOARD',
      full: ['boards', 'units', 'amenities', 'announcements', 'attachments', 'reservations', 'tasks', 'task_comments'],
      appendOnly: ['payment_info_audit', 'task_events', 'board_opening_balance_audit'], // S8-01 / S11-06: bitácoras, solo inserción
      noRemove: ['board_opening_balances'] }, // S11-06: saldo inicial (se corrige, no se borra)
    { name: 'billing', env: 'BILLING',
      full: ['charges', 'payments', 'unit_credits', 'fee_schedules', 'expenses', 'charge_generation_runs'],
      appendOnly: [] },
  ];
  const NAME_RE = /^[A-Za-z0-9]{4,64}$/;
  const PWD_RE = /^[A-Za-z0-9]{24,128}$/; // hex/alfanumérico: va dentro de la URI de cada servicio sin escapar

  const admin = db.getSiblingDB('admin');
  const st = admin.runCommand({ connectionStatus: 1 });
  if (!st.authInfo || !st.authInfo.authenticatedUsers || st.authInfo.authenticatedUsers.length === 0) {
    const ru = process.env.MONGO_INITDB_ROOT_USERNAME;
    const rp = process.env.MONGO_INITDB_ROOT_PASSWORD;
    if (!ru || !rp) throw new Error('S5-04: faltan MONGO_INITDB_ROOT_USERNAME/PASSWORD en el entorno del contenedor mongo');
    admin.auth(ru, rp);
  }

  // Volumen existente recién levantado: esperar a que el nodo sea PRIMARY (en initdb el mongod temporal es
  // standalone y ya es escribible).
  for (let i = 0; i < 90 && !db.hello().isWritablePrimary; i++) sleep(1000);
  if (!db.hello().isWritablePrimary) throw new Error('S5-04: mongo no es PRIMARY tras 90 s');

  const cdb = db.getSiblingDB(DB);
  const seen = {};
  const serviceUsers = [];
  SERVICES.forEach(function (s) {
    const user = process.env['MONGO_' + s.env + '_API_USER'];
    const pwd = process.env['MONGO_' + s.env + '_API_PASSWORD'];
    if (!user || !pwd) throw new Error('S5-04: faltan MONGO_' + s.env + '_API_USER / MONGO_' + s.env + '_API_PASSWORD');
    if (!NAME_RE.test(user)) throw new Error('S5-04: MONGO_' + s.env + '_API_USER debe ser alfanumérico (4 a 64)');
    if (!PWD_RE.test(pwd)) throw new Error('S5-04: MONGO_' + s.env + '_API_PASSWORD debe ser alfanumérica de 24 a 128 (openssl rand -hex 32)');
    if (seen[user]) throw new Error('S5-04: el usuario de ' + s.name + '-api se repite con ' + seen[user] + '-api');
    seen[user] = s.name;
    serviceUsers.push(user);

    const role = 'condos_' + s.name + '_api';
    const privileges = s.full.map(function (c) { return { resource: { db: DB, collection: c }, actions: FULL }; })
      .concat(s.appendOnly.map(function (c) { return { resource: { db: DB, collection: c }, actions: APPEND_ONLY }; }))
      .concat((s.noRemove || []).map(function (c) { return { resource: { db: DB, collection: c }, actions: NO_REMOVE }; }));
    if (cdb.getRole(role)) cdb.updateRole(role, { privileges: privileges, roles: [] });
    else cdb.createRole({ role: role, privileges: privileges, roles: [] });

    const roles = [{ role: role, db: DB }];
    if (cdb.getUser(user)) cdb.updateUser(user, { pwd: pwd, roles: roles });
    else cdb.createUser({ user: user, pwd: pwd, roles: roles });
    print('>> S5-04: ' + s.name + '-api -> rol ' + role + ' (' + s.full.length + ' colecciones'
      + (s.appendOnly.length ? ', solo inserción en ' + s.appendOnly.join(', ') : '')
      + ((s.noRemove || []).length ? ', sin borrar en ' + s.noRemove.join(', ') : '') + ')');
  });

  // Usuarios previos de `condos` que no son de servicio (p. ej. el usuario de app compartido anterior a S5-04):
  // se reportan por nombre (sin contraseñas) para borrarlos a mano tras verificar (GO-LIVE §5.1).
  const all = cdb.getUsers();
  const legacy = (Array.isArray(all) ? all : all.users)
    .map(function (u) { return u.user; })
    .filter(function (u) { return serviceUsers.indexOf(u) < 0; });
  if (legacy.length) print('>> S5-04 AVISO: usuarios de condos que no son de servicio: ' + legacy.join(', ') + ' (ver GO-LIVE §5.1)');
})();
