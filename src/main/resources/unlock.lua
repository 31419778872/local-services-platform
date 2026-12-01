if(redis.call('get',KEYS[1] ==ARGV[1])) THEN
    return redis.call('del',KET[1])
end
return 0