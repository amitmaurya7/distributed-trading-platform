-- Disposable test database only. This fixture must work on V9 and V10.
insert into users(id,first_name,email,password,status) values
    (1,'Buyer','b@example.org','unused','ACTIVE'),(2,'Seller','s@example.org','unused','ACTIVE');
insert into accounts(id,user_id,account_number,account_type,status,available_balance,blocked_balance)
    values(1,1,'a','CASH','ACTIVE',590,410),(2,2,'b','CASH','ACTIVE',0,0);
insert into instruments(id,symbol,name,instrument_type,status) values(1,'A','A','STOCK','ACTIVE');
insert into holdings(account_id,instrument_id,quantity,average_price,blocked_quantity) values(2,1,10,42,5);
insert into orders(id,account_id,instrument_id,order_side,order_type,status,price,quantity,owner_id,reserved_amount)
    values(1,1,1,'BUY','LIMIT','MATCHED_PENDING_SETTLEMENT',100,4,1,400),
          (2,2,1,'SELL','LIMIT','MATCHED_PENDING_SETTLEMENT',90,4,2,null),
          (3,1,1,'BUY','LIMIT','CANCELLED',10,1,1,10);
update orders set created_at=created_at-interval '1 minute' where id=2;
insert into order_placements(reference,owner_id,account_id,instrument_id,request_key,quantity,price,
                             state,order_id,retry_at,order_side)
    select gen_random_uuid(),owner_id,account_id,1,id::text,quantity,price,'ACCEPTED',id,now(),order_side from orders;
insert into wallet_reservations(reference,owner_id,account_id,amount,state)
    select reference,1,1,400,'HELD' from order_placements where order_id=1
    union all select gen_random_uuid(),1,1,10,'HELD'
    union all select reference,1,1,10,'RELEASED' from order_placements where order_id=3;
insert into wallet_transactions(account_id,transaction_type,amount,status,reference_id,balance_after)
    select 1,'ORDER_BLOCK',400,'COMPLETED',reference::text,600 from order_placements where order_id=1;
insert into share_reservations(reference,owner_id,account_id,instrument_id,quantity,state)
    select reference,2,2,1,4,'HELD' from order_placements where order_id=2
    union all select gen_random_uuid(),2,2,1,1,'HELD';
insert into match_claims(execution_id,buy_order_id,sell_order_id,buy_reference,sell_reference,
                         instrument_id,quantity,price,confirmed_at)
    select gen_random_uuid(),1,2,b.reference,s.reference,1,4,90,now()
    from order_placements b,order_placements s where b.order_id=1 and s.order_id=2;
insert into trades(execution_id,buy_order_id,sell_order_id,instrument_id,quantity,price,total_amount)
    select execution_id,1,2,1,4,90,360 from match_claims;
