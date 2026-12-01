package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;
import org.springframework.transaction.annotation.Transactional;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);



    /*  public Result seckillVoucher(Long voucherId) {
              //1.查询优惠卷
              SeckillVoucher voucher = seckillVoucherService.getById(voucherId);
              //2.判断秒杀是否开始
              if(voucher.getBeginTime().isAfter(LocalDateTime.now())){
                  //3.未开始直接返回
                  return Result.fail("未开始");
              }
              if(voucher.getEndTime().isBefore(LocalDateTime.now())){
                  return Result.fail("已结束");
              }
              //4.开始查询库存
              Integer stock = voucher.getStock();
              //5.判断库存是否充足
              if(stock < 1){
                  return Result.fail("买完了");
              }
      //1.一人一单
              Long userId = UserHolder.getUser().getId();
              RLock lock = redissonClient.getLock("lock:order" + userId);
              boolean islock = lock.tryLock();
              if(!islock){

                  return Result.fail("下过了");
              }
              try {
                  IVoucherOrderService proxy =(IVoucherOrderService) AopContext.currentProxy();
                  return proxy.createVoucher(voucherId);
              } finally {
                  lock.unlock();
              }

          }*/
      @Transactional
      void createVoucher(VoucherOrder voucherOrder);

    void closeOrderAndRestoreStock(Long orderId);
}
