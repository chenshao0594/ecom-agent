-- Before RBAC, membership.active was the only enterprise account status.
update system_users set status=1
where status=0 and exists (
    select 1 from system_tenant t join membership m on m.tenant=t.workspace_id
    where t.id=system_users.tenant_id and m.login=system_users.username and not m.active
);
