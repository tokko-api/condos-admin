// S11-01 (ARQ-09): auditoría de UNA sola vez de datos legados (antes de redesplegar sobre una base que no sea vacía).
// La corre deploy/mongo/arq09-audit.sh dentro del contenedor mongo como root; las credenciales salen de
// process.env del contenedor (nunca de argv). Por omisión SOLO REPORTA; con ARQ09_APPLY=1 corrige.
//
// Revisa:
//  A. Documentos de billing (charges, payments, expenses, fee_schedules, unit_credits) cuyo orgId ≠ el orgId del
//     board al que pertenecen (resuelto en `boards`). Corrección: orgId := orgId del board. Los que apuntan a un
//     board inexistente solo se reportan (no hay a qué org moverlos; quedan invisibles por el filtro de orgId).
//  B. Membresías inyectadas (SEC-02 / S1-SEC-01) en user_profile.orgAssignments:
//     - SUPERADMIN en cualquier org distinta de la técnica 000000000000000000000000 → se quita la asignación;
//     - asignaciones a orgs que no existen en `tenants` → solo se reportan.
//     A cada perfil corregido se le sube auth_account.accountVersion (revoca sus sesiones: fail-closed).
// Idempotente: una segunda corrida no encuentra nada que corregir.
(function () {
  const APPLY = process.env.ARQ09_APPLY === '1';
  const PLATFORM_ORG = '000000000000000000000000';
  const BILLING = ['charges', 'payments', 'expenses', 'fee_schedules', 'unit_credits'];
  const MAX_LIST = 50; // ids listados por hallazgo (el conteo siempre es completo)

  const admin = db.getSiblingDB('admin');
  const st = admin.runCommand({ connectionStatus: 1 });
  if (!st.authInfo || !st.authInfo.authenticatedUsers || st.authInfo.authenticatedUsers.length === 0) {
    const ru = process.env.MONGO_INITDB_ROOT_USERNAME;
    const rp = process.env.MONGO_INITDB_ROOT_PASSWORD;
    if (!ru || !rp) throw new Error('ARQ-09: faltan MONGO_INITDB_ROOT_USERNAME/PASSWORD en el entorno del contenedor mongo');
    admin.auth(ru, rp);
  }
  const c = db.getSiblingDB('condos');
  const s = (v) => (v === null || v === undefined ? null : String(v));
  let findings = 0;    // todo lo encontrado
  let correctable = 0; // lo que --apply corrige
  let fixed = 0;
  const out = (line) => print(line);
  out('ARQ-09 ' + (APPLY ? 'MODO CORRECCIÓN (--apply)' : 'solo reporte (sin cambios)'));

  // ---- A. billing con orgId distinto del de su board
  const boardOrg = {};
  c.boards.find({}, { orgId: 1 }).forEach((b) => { boardOrg[s(b._id)] = s(b.orgId); });
  BILLING.forEach((col) => {
    const wrong = {}; // orgId correcto -> [_id]
    const orphan = [];
    c.getCollection(col).find({}, { orgId: 1, boardId: 1 }).forEach((d) => {
      const bid = s(d.boardId);
      if (!bid || !(bid in boardOrg)) { orphan.push(d._id); return; }
      const want = boardOrg[bid];
      if (s(d.orgId) !== want) (wrong[want] = wrong[want] || []).push(d._id);
    });
    const nWrong = Object.keys(wrong).reduce((n, k) => n + wrong[k].length, 0);
    findings += nWrong + orphan.length;
    correctable += nWrong;
    out(`A ${col}: orgId distinto del board=${nWrong} sin board=${orphan.length}`);
    if (nWrong) out('  ids: ' + [].concat(...Object.values(wrong)).slice(0, MAX_LIST).map(s).join(' '));
    if (orphan.length) out('  sin board (solo reporte): ' + orphan.slice(0, MAX_LIST).map(s).join(' '));
    if (APPLY) {
      Object.keys(wrong).forEach((org) => {
        const r = c.getCollection(col).updateMany({ _id: { $in: wrong[org] } }, { $set: { orgId: org } });
        fixed += r.modifiedCount;
      });
    }
  });

  // ---- B. membresías inyectadas
  const tenants = {};
  c.tenants.find({}, { _id: 1 }).forEach((t) => { tenants[s(t._id)] = true; });
  const injected = [];
  const unknownOrg = [];
  c.user_profile.find({}, { orgAssignments: 1 }).forEach((p) => {
    (p.orgAssignments || []).forEach((a) => {
      const org = s(a.orgId);
      if (a.role === 'SUPERADMIN' && org !== PLATFORM_ORG) injected.push({ id: p._id, org });
      else if (a.role !== 'SUPERADMIN' && !tenants[org]) unknownOrg.push({ id: p._id, org, role: a.role });
    });
  });
  findings += injected.length + unknownOrg.length;
  correctable += injected.length;
  out(`B SUPERADMIN fuera de la org técnica=${injected.length} asignaciones a orgs inexistentes=${unknownOrg.length}`);
  injected.slice(0, MAX_LIST).forEach((x) => out(`  superadmin inyectado: perfil ${s(x.id)} org ${x.org}`));
  unknownOrg.slice(0, MAX_LIST).forEach((x) => out(`  org inexistente (solo reporte): perfil ${s(x.id)} org ${x.org} rol ${x.role}`));
  if (APPLY && injected.length) {
    const ids = [...new Set(injected.map((x) => s(x.id)))];
    injected.forEach((x) => {
      const r = c.user_profile.updateOne({ _id: x.id },
        { $pull: { orgAssignments: { role: 'SUPERADMIN', orgId: { $ne: ObjectId(PLATFORM_ORG) } } } });
      fixed += r.modifiedCount;
    });
    const r = c.auth_account.updateMany({ _id: { $in: ids } }, { $inc: { accountVersion: 1 }, $set: { updatedAt: new Date() } });
    out(`  sesiones revocadas (accountVersion+1): ${r.modifiedCount}`);
  }

  out(`ARQ-09 RESUMEN hallazgos=${findings} corregibles=${correctable}` + (APPLY ? ` corregidos=${fixed}` : ''));
  // Solo reporte con algo corregible -> código 3 (para que el operador no lo pase por alto). Lo de "solo reporte"
  // (sin board / org inexistente) se decide a mano: no cambia el código de salida.
  if (!APPLY && correctable > 0) quit(3);
})();
