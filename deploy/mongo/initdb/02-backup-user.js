// S2-11 (S2-SEC-10): usuario SOLO de respaldo para deploy/backup.sh (en lugar del root).
// Roles: backup (lectura de todas las bases para mongodump) + clusterMonitor (lectura del oplog con --oplog).
// Se ejecuta SOLO en el primer arranque (base nueva, D3). En una base existente, créalo a mano con el root
// (mismo comando; ver GO-LIVE §5).
var bkUser = process.env.MONGO_BACKUP_USER;
var bkPwd = process.env.MONGO_BACKUP_PASSWORD;

if (!bkUser || !bkPwd) {
  throw new Error('MONGO_BACKUP_USER y MONGO_BACKUP_PASSWORD deben estar definidas al iniciar el contenedor de mongo');
}

db = db.getSiblingDB('admin');
db.createUser({
  user: bkUser,
  pwd: bkPwd,
  roles: [{ role: 'backup', db: 'admin' }, { role: 'clusterMonitor', db: 'admin' }]
});
print('>> Created backup user ' + bkUser);
